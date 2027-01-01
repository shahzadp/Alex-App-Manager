package io.github.shahzadp.appmanager.data

import org.junit.Assert.assertEquals
import org.junit.Test

class ReleasesTest {

    @Test
    fun parsesApkNamesFromExpandedAssetsHtml() {
        val html = """
            <a href="/shahzadp/4GamesbyAlex/releases/download/v1.46/legacy-horizon.apk">a</a>
            <a href="/shahzadp/4GamesbyAlex/releases/download/v1.46/app-release.apk">b</a>
            <a href="/shahzadp/4GamesbyAlex/releases/download/v1.46/mapping.txt">c</a>
            <a href="/shahzadp/DoL-by-Alex/releases/download/v0.5.13.8/DoL-by-Alex-0.5.13.8-release.apk">d</a>
        """.trimIndent()
        assertEquals(
            listOf("legacy-horizon.apk", "app-release.apk", "DoL-by-Alex-0.5.13.8-release.apk"),
            parseExpandedAssetNames(html),
        )
    }

    @Test
    fun choosesAssetByPatternThenPinnedThenFirst() {
        assertEquals(
            "app-release.apk",
            chooseExpandedAssetName(
                listOf("app-release.apk", "legacy-horizon.apk"),
                Regex("^app-release\\.apk$"),
                "legacy-horizon.apk",
            ),
        )
        assertEquals(
            "DoL-by-Alex-0.5.13.8-release.apk",
            chooseExpandedAssetName(
                listOf("DoL-by-Alex-0.5.13.8-release.apk"),
                Regex(".*-release\\.apk$"),
                "DoL-by-Alex-0.5.13.6-release.apk",
            ),
        )
        // A stale pattern must never stop the manager from offering an APK.
        assertEquals(
            "app-release.apk",
            chooseExpandedAssetName(
                listOf("app-release.apk"),
                Regex(".*horizon.*\\.apk$"),
                "4GamesbyAlex-1.37-horizon.apk",
            ),
        )
    }
}
