package io.github.shahzadp.appmanager.data

import android.content.Context
import io.github.shahzadp.appmanager.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class ReleaseAsset(
    val name: String,
    val size: Long,
    val url: String,
)

data class Release(
    val tag: String,
    val title: String,
    val notes: String,
    val publishedAt: String?,
    val assets: List<ReleaseAsset>,
    val fetchedAt: Long,
    val fromNetwork: Boolean,
) {
    val version: String
        get() = tag.removePrefix("v").removePrefix("V").ifBlank { tag }

    /** Picks the APK this entry cares about, honouring the catalogue's pattern. */
    fun apk(item: CatalogItem): ReleaseAsset? {
        val usable = assets.filter { it.isHttpUrl() }
        val pattern = item.assetPattern
        if (pattern != null) {
            usable.firstOrNull { pattern.matches(it.name) }?.let { return it }
        }
        return usable.firstOrNull { it.name.endsWith(".apk", ignoreCase = true) }
    }
}

private fun ReleaseAsset.isHttpUrl(): Boolean =
    url.startsWith("https://", ignoreCase = true) ||
        url.startsWith("http://", ignoreCase = true)

sealed interface FetchOutcome {
    data class Updated(val release: Release) : FetchOutcome
    data class Unchanged(val release: Release) : FetchOutcome
    data class Failed(val message: String) : FetchOutcome
}

class ReleaseRepository(context: Context) {

    private val prefs = context.getSharedPreferences("release-cache", Context.MODE_PRIVATE)

    /** What ships inside the APK, used before the first successful refresh. */
    fun pinned(item: CatalogItem): Release {
        val assets = item.pinnedAsset?.let { asset ->
            canonicalDownloadUrl(item.repo, "v${item.pinnedVersion}", asset)?.let { url ->
                listOf(
                    ReleaseAsset(
                        name = asset,
                        size = item.pinnedSize,
                        url = url,
                    ),
                )
            }
        }.orEmpty()
        return Release(
            tag = "v${item.pinnedVersion}",
            title = item.name,
            notes = "",
            publishedAt = null,
            assets = assets,
            fetchedAt = 0L,
            fromNetwork = false,
        )
    }

    fun cached(item: CatalogItem): Release? {
        val raw = prefs.getString(key(item.id), null) ?: return null
        return runCatching { parseRelease(JSONObject(raw), item) }.getOrNull()
    }

    fun load(item: CatalogItem): Release = cached(item) ?: pinned(item)

    fun lastFetch(item: CatalogItem): Long =
        prefs.getLong(lastFetchKey(item.id), 0L)

    /**
     * Probes GitHub without ever touching api.github.com. The unauthenticated REST
     * API allows only 60 requests an hour, which a seven-app catalogue exhausts
     * quickly if even one repository falls back to `releases/latest`.
     *
     * Routine checks use three unmetered github.com endpoints instead:
     *  1. `releases.atom` provides the current tag and release notes.
     *  2. `releases/expanded_assets/<tag>` lists the real APK filenames, so a
     *     renamed asset (e.g. `…-horizon.apk` -> `app-release.apk`) never forces
     *     an API call.
     *  3. A HEAD on the CDN download URL gives the true APK size.
     *
     * If github.com is unavailable or throttles, cached (or pinned) versions stay
     * authoritative and a short cooldown prevents retry storms.
     */
    suspend fun fetch(item: CatalogItem): FetchOutcome = withContext(Dispatchers.IO) {
        val repo = item.repo ?: return@withContext FetchOutcome.Failed("This entry is not hosted on GitHub.")
        if (isCoolingDown()) return@withContext FetchOutcome.Unchanged(cached(item) ?: pinned(item))

        val probe = probeRss(item)
        if (probe == null) {
            markChecked(item)
            return@withContext FetchOutcome.Unchanged(cached(item) ?: pinned(item))
        }
        markChecked(item)

        val cachedNow = cached(item)
        val asset = discoverAsset(item, probe.tag)
        when {
            cachedNow != null && cachedNow.tag == probe.tag -> {
                val cachedAsset = cachedNow.apk(item)
                if (asset != null && (
                    cachedAsset == null ||
                        cachedAsset.size != asset.size ||
                        cachedAsset.url != asset.url
                    )
                ) {
                    val fixed = probe.copy(assets = listOf(asset))
                    store(item, fixed)
                    FetchOutcome.Updated(fixed)
                } else {
                    FetchOutcome.Unchanged(cachedNow)
                }
            }

            asset != null -> {
                val fixed = probe.copy(assets = listOf(asset))
                store(item, fixed)
                FetchOutcome.Updated(fixed)
            }

            else -> FetchOutcome.Unchanged(cachedNow ?: pinned(item))
        }
    }

    /** Atom gives the tag; expanded assets + HEAD give the real APK and its size. */
    private fun discoverAsset(item: CatalogItem, tag: String): ReleaseAsset? {
        val names = probeExpandedAssets(item, tag)
        val chosen = chooseExpandedAssetName(names, item.assetPattern, item.pinnedAsset)
        if (chosen != null) {
            val url = canonicalDownloadUrl(item.repo, tag, chosen) ?: return null
            val size = headAsset(url)
            if (size != null) return ReleaseAsset(chosen, size, url)
            if (isCoolingDown()) return null
        }
        // Last resort when the expanded-assets fragment is unavailable: try the
        // catalogue's pinned naming convention, but only advertise it if HEAD
        // confirms the file actually exists.
        val guessed = guessAssetName(item, tag)?.let { name ->
            canonicalDownloadUrl(item.repo, tag, name)?.let { url -> name to url }
        }
        if (guessed != null) {
            val size = headAsset(guessed.second)
            if (size != null) return ReleaseAsset(guessed.first, size, guessed.second)
        }
        return null
    }

    /** Parses the public `releases.atom` feed; returns null on any trouble. */
    private fun probeRss(item: CatalogItem): Release? {
        val repo = item.repo ?: return null
        if (isCoolingDown()) return null
        var connection: HttpURLConnection? = null
        try {
            connection = (URL("https://github.com/$repo/releases.atom").openConnection()
                as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 12_000
                readTimeout = 20_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/atom+xml")
                // Never send If-None-Match: the feed keeps the same weak ETag
                // across content changes, so the app could get stuck on 304.
                setRequestProperty("User-Agent", userAgent())
            }

            val code = connection.responseCode
            if (code == 403 || code == 429) {
                startCooldown()
                return null
            }
            if (code !in 200..299) return null

            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val entry = Regex("(?s)<entry>.*?</entry>").find(body)?.value ?: return null
            val tag = Regex("releases/tag/([^\"'<]+)").find(entry)?.groupValues?.get(1)?.let(::urlDecode)
                ?.takeIf { it.isNotBlank() }
                ?: return null
            val title = Regex("<title[^>]*>(.*?)</title>", RegexOption.IGNORE_CASE)
                .find(entry)?.groupValues?.get(1)?.let(::stripHtml)?.trim()
                ?.ifBlank { tag } ?: tag
            val updated = Regex("<updated>(.*?)</updated>").find(entry)?.groupValues?.get(1)
            val notes = Regex("(?s)<content[^>]*>(.*?)</content>", RegexOption.IGNORE_CASE)
                .find(entry)?.groupValues?.get(1)
                ?: Regex("(?s)<summary[^>]*>(.*?)</summary>", RegexOption.IGNORE_CASE).find(entry)?.groupValues?.get(1)
                ?: ""
            return Release(
                tag = tag,
                title = title,
                notes = stripHtml(notes),
                publishedAt = updated,
                assets = emptyList(),
                fetchedAt = System.currentTimeMillis(),
                fromNetwork = true,
            )
        } catch (_: Throwable) {
            return null
        } finally {
            connection?.disconnect()
        }
    }

    /** GitHub's HTML asset fragment for a tag: real filenames, no API budget. */
    private fun probeExpandedAssets(item: CatalogItem, tag: String): List<String> {
        val repo = item.repo ?: return emptyList()
        if (isCoolingDown()) return emptyList()
        var connection: HttpURLConnection? = null
        try {
            val encodedTag = encodePathSegment(tag)
            connection = (URL("https://github.com/$repo/releases/expanded_assets/$encodedTag")
                .openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 12_000
                readTimeout = 20_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "text/html")
                setRequestProperty("User-Agent", userAgent())
            }
            val code = connection.responseCode
            if (code == 403 || code == 429) {
                startCooldown()
                return emptyList()
            }
            if (code !in 200..299) return emptyList()
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            return parseExpandedAssetNames(body)
        } catch (_: Throwable) {
            return emptyList()
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * Catalogue assets keep stable names, but DoL-style names embed the version
     * ("DoL-by-Alex-0.5.13.6-release.apk"); substitute the new tag so HEAD checks
     * and called downloads stay valid for releases we haven't seen yet.
     */
    private fun guessAssetName(item: CatalogItem, tag: String): String? {
        val base = item.pinnedAsset ?: return null
        val bare = tag.removePrefix("v").removePrefix("V")
        val pinned = item.pinnedVersion
        return if (pinned.isNotBlank() && base.contains(pinned)) {
            base.replace(pinned, bare)
        } else {
            base
        }
    }

    /** True when the (possibly CDN-hosted) asset exists; HEAD with no API budget.
     *  Returns the asset's Content-Length when known, or 0 when the asset exists
     *  but the server doesn't report a size, or null when it doesn't exist. */
    private fun headAsset(url: String): Long? {
        if (isCoolingDown()) return null
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = 12_000
                readTimeout = 20_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", userAgent())
            }
            when (val code = connection.responseCode) {
                403, 429 -> {
                    startCooldown()
                    null
                }
                in 200..299 -> connection.contentLengthLong.takeIf { it > 0 } ?: 0L
                else -> null
            }
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun markChecked(item: CatalogItem) {
        prefs.edit().putLong(lastFetchKey(item.id), System.currentTimeMillis()).apply()
    }

    private fun startCooldown() {
        prefs.edit().putLong(COOLDOWN_KEY, System.currentTimeMillis() + WEB_COOLDOWN_MS).apply()
    }

    private fun isCoolingDown(): Boolean =
        System.currentTimeMillis() < prefs.getLong(COOLDOWN_KEY, 0L)

    private fun userAgent(): String =
        "AlexApps/${BuildConfig.VERSION_NAME} (+https://github.com/shahzadp)"

    private fun stripHtml(raw: String): String {
        if (raw.isBlank()) return ""
        val decoded = decodeEntities(
            raw.replace("<![CDATA[", "").replace("]]>", ""),
        )
        val text = decoded
            .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("<li>", RegexOption.IGNORE_CASE), "- ")
            .replace(Regex("</(p|div|h[1-6]|ul|ol)>", RegexOption.IGNORE_CASE), "\n\n")
            .replace(Regex("</li>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("<[^>]+>"), "")
        return text
            .replace('\u00A0', ' ')
            .replace(Regex("[ \\t]*\n[ \\t]*"), "\n")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }

    private fun decodeEntities(value: String): String = value
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&nbsp;", " ")

    private fun store(item: CatalogItem, release: Release) {
        val json = JSONObject().apply {
            put("tag", release.tag)
            put("title", release.title)
            put("notes", release.notes)
            put("publishedAt", release.publishedAt ?: JSONObject.NULL)
            put("fetchedAt", release.fetchedAt)
            put(
                "assets",
                JSONArray().apply {
                    release.assets.forEach { asset ->
                        put(
                            JSONObject().apply {
                                put("name", asset.name)
                                put("size", asset.size)
                                put("url", asset.url)
                            },
                        )
                    }
                },
            )
        }
        prefs.edit()
            .putString(key(item.id), json.toString())
            .putLong(lastFetchKey(item.id), release.fetchedAt)
            .apply()
    }

    /** Parses the stored release entry; returns null on trouble. */
    private fun parseRelease(json: JSONObject, item: CatalogItem): Release {
        val tag = json.optString("tag").ifBlank { json.optString("tag_name") }
            .ifBlank { "v${item.pinnedVersion}" }
        val assetsJson = json.optJSONArray("assets") ?: JSONArray()
        val assets = buildList {
            for (index in 0 until assetsJson.length()) {
                val asset = assetsJson.optJSONObject(index) ?: continue
                val name = asset.optString("name")
                if (!name.endsWith(".apk", ignoreCase = true)) continue
                val rawUrl = asset.optString("url")
                val url = if (rawUrl.startsWith("https://", ignoreCase = true) ||
                    rawUrl.startsWith("http://", ignoreCase = true)
                ) {
                    rawUrl
                } else {
                    canonicalDownloadUrl(item.repo, tag, name) ?: continue
                }
                add(
                    ReleaseAsset(
                        name = name,
                        size = asset.optLong("size", 0L),
                        url = url,
                    ),
                )
            }
        }
        if (assets.isEmpty() && json.has("assets")) {
            // A stored entry with no usable APK URLs is worse than no entry
            // at all (downloads would fetch the API JSON endpoint instead of
            // the APK). Treat it as absent and let the caller re-fetch.
            throw IllegalStateException("no usable APK assets")
        }
        return Release(
            tag = tag,
            title = json.optString("title").ifBlank { json.optString("name") }.ifBlank { item.name },
            notes = json.optString("notes").ifBlank { json.optString("body") },
            publishedAt = json.optString("publishedAt").takeIf { it.isNotBlank() && it != "null" }
                ?: json.optString("published_at").takeIf { it.isNotBlank() && it != "null" },
            assets = assets,
            fetchedAt = json.optLong("fetchedAt", System.currentTimeMillis()),
            fromNetwork = false,
        )
    }

    private fun key(id: String) = "release:$id"
    private fun lastFetchKey(id: String) = "fetched:$id"

    private companion object {
        /** Back off from github.com for a while if it starts returning 403/429. */
        const val WEB_COOLDOWN_MS = 15 * 60 * 1000L
        const val COOLDOWN_KEY = "web_cooldown_until"
    }
}

internal fun canonicalDownloadUrl(repo: String?, tag: String, name: String): String? {
    if (repo.isNullOrBlank() || tag.isBlank()) return null
    return "https://github.com/$repo/releases/download/${encodePathSegment(tag)}/${encodePathSegment(name)}"
}

internal fun encodePathSegment(value: String): String =
    URLEncoder.encode(value, "UTF-8").replace("+", "%20")

internal fun urlDecode(value: String): String = runCatching {
    java.net.URLDecoder.decode(value, "UTF-8")
}.getOrDefault(value)

/** Extracts decoded APK filenames from GitHub's expanded-assets HTML fragment. */
internal fun parseExpandedAssetNames(html: String): List<String> {
    val href = Regex("""(?i)href=["']([^"']*?/releases/download/[^/]+/[^"']+?\.apk)["']""")
    return href.findAll(html)
        .map { urlDecode(it.groupValues[1].substringAfterLast('/')) }
        .toList()
}

/** Prefers the catalogue's pattern, then the pinned filename, then any APK. */
internal fun chooseExpandedAssetName(
    names: List<String>,
    assetPattern: Regex?,
    pinnedAsset: String?,
): String? {
    val apks = names.filter { it.endsWith(".apk", ignoreCase = true) }.distinct()
    if (apks.isEmpty()) return null
    if (assetPattern != null) {
        apks.firstOrNull(assetPattern::matches)?.let { return it }
    }
    if (pinnedAsset != null) {
        apks.firstOrNull { it.equals(pinnedAsset, ignoreCase = true) }?.let { return it }
    }
    return apks.firstOrNull()
}
