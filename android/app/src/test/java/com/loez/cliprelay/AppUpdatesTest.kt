package com.loez.cliprelay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdatesTest {
    @Test fun betaOrdering() {
        assertTrue(AppUpdates.isNewer("0.3.0-beta.1","0.2.15"))
        assertTrue(AppUpdates.isNewer("0.3.0-beta.10","0.3.0-beta.9"))
        assertTrue(AppUpdates.isNewer("v0.3.0","0.3.0-beta.10"))
        assertFalse(AppUpdates.isNewer("v0.3.0-beta.10","0.3.0"))
        assertFalse(AppUpdates.isNewer("0.2.15","0.3.0-beta.1"))
    }

    @Test
    fun comparesStableTagsNumerically() {
        assertTrue(AppUpdates.isNewer("v0.1.10", "0.1.4"))
        assertTrue(AppUpdates.isNewer("v1.0.0", "0.9.9"))
        assertTrue(AppUpdates.isNewer("0.2.5+13", "0.2.4"))
        assertTrue(AppUpdates.isNewer("0.2.4+13", "0.2.4+12"))
        assertFalse(AppUpdates.isNewer("v0.1.4", "0.1.4"))
        assertFalse(AppUpdates.isNewer("v0.1.3", "0.1.4"))
        assertFalse(AppUpdates.isNewer("0.2.4+12", "0.2.4"))
    }

    @Test
    fun parsesHubUpdateAvailableAndDirectDownloadUrl() {
        val body = """
            {
              "updateAvailable": true,
              "latest": {
                "version": "0.2.5+13",
                "buildNumber": 13,
                "channel": "debug",
                "notes": ["双源更新检查"],
                "pageUrl": "https://apps.lioez.top/?app=cliprelay",
                "file": {
                  "platform": "android",
                  "arch": "universal",
                  "url": "https://apps.lioez.top/downloads/cliprelay/0.2.5-13/cliprelay-android-universal-abc.apk"
                }
              }
            }
        """.trimIndent()
        val result = AppUpdates.parseHubResponse(body, "0.2.4", 12)
        assertTrue(result is SourceCheck.Available)
        val update = (result as SourceCheck.Available).update
        assertEquals(UpdateSource.HUB, update.source)
        assertEquals("0.2.5+13", update.version)
        assertEquals(
            "https://apps.lioez.top/downloads/cliprelay/0.2.5-13/cliprelay-android-universal-abc.apk",
            update.url
        )
        assertEquals(listOf("双源更新检查"), update.notes)
    }

    @Test
    fun parsesHubUpToDateAndNullLatest() {
        val upToDate = AppUpdates.parseHubResponse(
            """{"updateAvailable":false,"latest":{"version":"0.2.4+12","buildNumber":12}}""",
            "0.2.4",
            12
        )
        assertEquals(SourceCheck.UpToDate("0.2.4+12"), upToDate)

        val empty = AppUpdates.parseHubResponse("""{"updateAvailable":false,"latest":null}""", "0.2.4", 12)
        assertEquals(SourceCheck.UpToDate(null), empty)
    }

    @Test
    fun parsesGitHubRelease() {
        val digest = "a".repeat(64)
        val avail = AppUpdates.parseGitHubResponse(
            """
            {
              "tag_name": "v0.2.5",
              "html_url": "https://github.com/lioez/cliprelay/releases/tag/v0.2.5",
              "assets": [
                {
                  "name": "ClipRelay-android-release.apk",
                  "browser_download_url": "https://github.com/lioez/cliprelay/releases/download/v0.2.5/ClipRelay-android-release.apk",
                  "digest": "sha256:$digest"
                }
              ]
            }
            """.trimIndent(),
            "0.2.4"
        )
        assertTrue(avail is SourceCheck.Available)
        val update = (avail as SourceCheck.Available).update
        assertEquals("v0.2.5", update.version)
        assertEquals(
            "https://github.com/lioez/cliprelay/releases/download/v0.2.5/ClipRelay-android-release.apk",
            update.apkUrl
        )
        assertEquals(digest, update.sha256)

        val same = AppUpdates.parseGitHubResponse(
            """{"tag_name":"v0.2.4"}""",
            "0.2.4"
        )
        assertEquals(SourceCheck.UpToDate("v0.2.4"), same)
    }

    @Test
    fun reportSummarizesMixedAndFailureStates() {
        val hubAvail = SourceCheck.Available(
            SourceUpdate(
                source = UpdateSource.HUB,
                version = "0.2.5+13",
                url = "https://apps.lioez.top/dl.apk",
                pageUrl = AppUpdates.HUB_PAGE,
                apkUrl = "https://apps.lioez.top/dl.apk"
            )
        )
        val ghAvail = SourceCheck.Available(
            SourceUpdate(UpdateSource.GITHUB, "v0.2.5", "https://github.com/lioez/cliprelay/releases/tag/v0.2.5", AppUpdates.GITHUB_RELEASES)
        )

        val both = UpdateCheckReport(hubAvail, ghAvail)
        assertTrue(both.hasUpdate)
        assertTrue(both.summaryLine().contains("下载站 0.2.5+13"))
        assertTrue(both.summaryLine().contains("GitHub v0.2.5"))

        val hubOnly = UpdateCheckReport(hubAvail, SourceCheck.Failed("timeout"))
        assertTrue(hubOnly.hasUpdate)
        assertTrue(hubOnly.summaryLine().contains("GitHub 暂不可达"))

        val okPartial = UpdateCheckReport(SourceCheck.UpToDate("0.2.4+12"), SourceCheck.Failed("timeout"))
        assertFalse(okPartial.hasUpdate)
        assertFalse(okPartial.allFailed)
        assertTrue(okPartial.summaryLine().contains("下载站已确认"))

        val failed = UpdateCheckReport(SourceCheck.Failed("err"), SourceCheck.Failed("err"))
        assertTrue(failed.allFailed)

        assertTrue(both.shouldNotify(""))
        assertFalse(both.shouldNotify("0.2.5+13"))
        assertEquals(UpdateSource.HUB, both.preferredInAppUpdate?.source)
    }

    @Test
    fun buildsHubUrlAndMapsAbi() {
        assertEquals("arm64", AppUpdates.detectArch(arrayOf("arm64-v8a", "armeabi-v7a")))
        assertEquals("x86_64", AppUpdates.detectArch(arrayOf("x86_64")))
        assertEquals("universal", AppUpdates.detectArch(emptyArray()))
        assertEquals(
            "https://apps.lioez.top/api/updates?software=cliprelay&platform=android&arch=arm64&channel=debug&build=12",
            AppUpdates.hubUpdateUrl("arm64", "debug", 12)
        )
    }

    @Test
    fun parsesAndMergesChangelogNewestFirst() {
        val catalog = """
            {
              "software": [
                {
                  "id": "cliprelay",
                  "releases": [
                    {"version": "0.2.13+21", "date": "2026-12-15T10:00:00Z", "notes": ["新增更新日志"]},
                    {"version": "0.2.13", "date": "2026-12-15T10:05:00Z", "notes": ["新增更新日志"]},
                    {"version": "0.2.12", "date": "2026-12-14T08:15:00Z", "notes": ["自动更新公告"]}
                  ]
                }
              ]
            }
        """.trimIndent()
        val parsed = AppUpdates.parseCatalogChangelog(catalog)
        assertEquals(2, parsed.size)
        assertEquals("v0.2.13", parsed.first().version)
        assertEquals("2026-12-15", parsed.first().date)

        val merged = AppUpdates.mergeChangelog(parsed, AppUpdates.builtinChangelog)
        assertEquals("v0.2.13", merged.first().version)
        assertEquals("v0.1.4", merged.last().version)
    }
}
