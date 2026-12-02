package io.github.shahzadp.appmanager.install

import android.content.Context
import androidx.core.content.edit

/**
 * Enough state to finish — or resume — a download after the process is killed.
 * One entry per app id, kept in app-private SharedPreferences.
 */
data class DownloadCheckpoint(
    val appId: String,
    val url: String,
    val path: String,
    val label: String,
    val total: Long,
    val received: Long = 0L,
    val eTag: String? = null,
)

class DownloadCheckpointStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("download-checkpoints", Context.MODE_PRIVATE)

    fun save(checkpoint: DownloadCheckpoint) {
        prefs.edit()
            .putStringSet(KEY_ACTIVE, prefs.getStringSet(KEY_ACTIVE, emptySet()).orEmpty() + checkpoint.appId)
            .putString(key(checkpoint.appId, KEY_URL), checkpoint.url)
            .putString(key(checkpoint.appId, KEY_PATH), checkpoint.path)
            .putString(key(checkpoint.appId, KEY_LABEL), checkpoint.label)
            .putLong(key(checkpoint.appId, KEY_TOTAL), checkpoint.total)
            .putLong(key(checkpoint.appId, KEY_RECEIVED), checkpoint.received)
            .putString(key(checkpoint.appId, KEY_ETAG), checkpoint.eTag)
            .apply()
    }

    fun load(appId: String): DownloadCheckpoint? {
        val url = prefs.getString(key(appId, KEY_URL), null) ?: return null
        val path = prefs.getString(key(appId, KEY_PATH), null) ?: return null
        return DownloadCheckpoint(
            appId = appId,
            url = url,
            path = path,
            label = prefs.getString(key(appId, KEY_LABEL), appId).orEmpty(),
            total = prefs.getLong(key(appId, KEY_TOTAL), 0L),
            received = prefs.getLong(key(appId, KEY_RECEIVED), 0L),
            eTag = prefs.getString(key(appId, KEY_ETAG), null),
        )
    }

    fun all(): List<DownloadCheckpoint> =
        prefs.getStringSet(KEY_ACTIVE, emptySet()).orEmpty().mapNotNull(::load)

    fun remove(appId: String) {
        prefs.edit {
            remove(key(appId, KEY_URL))
            remove(key(appId, KEY_PATH))
            remove(key(appId, KEY_LABEL))
            remove(key(appId, KEY_TOTAL))
            remove(key(appId, KEY_RECEIVED))
            remove(key(appId, KEY_ETAG))
            val remaining = prefs.getStringSet(KEY_ACTIVE, emptySet()).orEmpty() - appId
            putStringSet(KEY_ACTIVE, remaining)
        }
    }

    private fun key(appId: String, suffix: String) = "$appId:$suffix"

    private companion object {
        const val KEY_ACTIVE = "active"
        const val KEY_URL = "url"
        const val KEY_PATH = "path"
        const val KEY_LABEL = "label"
        const val KEY_TOTAL = "total"
        const val KEY_RECEIVED = "received"
        const val KEY_ETAG = "etag"
    }
}
