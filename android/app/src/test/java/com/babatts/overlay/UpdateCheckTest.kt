package com.babatts.overlay

import com.babatts.overlay.update.AppUpdater
import com.babatts.overlay.update.UpdateCheck
import com.babatts.overlay.update.UpdateException
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.MessageDigest

class UpdateCheckTest {
    @get:Rule val temp = TemporaryFolder()

    private val dl = "https://github.com/${UpdateCheck.REPO}/releases/download"

    private fun release(
        tag: String,
        draft: Boolean = false,
        apk: String? = "baba-tts-${tag}.apk",
        sums: Boolean = true,
        apkUrl: String? = null,
        size: Long = 1000
    ): String {
        val assets = buildList {
            if (apk != null) add("""{"name":"$apk","size":$size,"browser_download_url":"${apkUrl ?: "$dl/$tag/$apk"}"}""")
            if (sums) add("""{"name":"SHA256SUMS.txt","size":100,"browser_download_url":"$dl/$tag/SHA256SUMS.txt"}""")
        }
        return """{"tag_name":"$tag","draft":$draft,"prerelease":true,"body":"notes $tag","assets":[${assets.joinToString(",")}]}"""
    }

    private fun json(vararg releases: String) = "[${releases.joinToString(",")}]"

    @Test
    fun versionsCompareByNumber() {
        assertTrue(UpdateCheck.isNewer("0.0.10-beta", "0.0.9-beta"))
        assertTrue(UpdateCheck.isNewer("0.1.0-beta", "0.0.99-beta"))
        assertFalse(UpdateCheck.isNewer("0.0.6-beta", "0.0.6-beta"))
        assertFalse(UpdateCheck.isNewer("0.0.6", "0.0.6-beta"))
        assertFalse(UpdateCheck.isNewer("0.0.5-beta", "0.0.6-beta"))
        assertFalse(UpdateCheck.isNewer("garbage", "0.0.6-beta"))
        assertNull(UpdateCheck.parseVersion("1.2"))
    }

    @Test
    fun picksNewestValidAndroidRelease() {
        val found = UpdateCheck.newestRelease(
            json(
                release("android-v0.0.7-beta"),
                release("android-v0.0.9-beta", draft = true),
                release("v0.9.0-beta"),
                release("android-v0.0.8-beta"),
                release("android-v0.0.5-beta")
            ),
            "0.0.6-beta"
        )!!
        assertEquals("0.0.8-beta", found.version)
        assertEquals("$dl/android-v0.0.8-beta/baba-tts-android-v0.0.8-beta.apk", found.apkUrl)
        assertEquals("$dl/android-v0.0.8-beta/SHA256SUMS.txt", found.sumsUrl)
        assertEquals("notes android-v0.0.8-beta", found.notes)
    }

    @Test
    fun skipsReleasesWithoutHashesOrWithForeignUrls() {
        val current = "0.0.6-beta"
        assertNull(UpdateCheck.newestRelease(json(release("android-v0.0.7-beta", sums = false)), current))
        assertNull(UpdateCheck.newestRelease(json(release("android-v0.0.7-beta", apk = null)), current))
        assertNull(UpdateCheck.newestRelease(json(release("android-v0.0.7-beta", apk = "other.apk")), current))
        assertNull(
            UpdateCheck.newestRelease(
                json(release("android-v0.0.7-beta", apkUrl = "https://evil.example/baba-tts-android-v0.0.7-beta.apk")),
                current
            )
        )
        assertNull(
            UpdateCheck.newestRelease(
                json(release("android-v0.0.7-beta", apkUrl = "$dl/android-v0.0.6-beta/baba-tts-android-v0.0.7-beta.apk")),
                current
            )
        )
        assertNull(UpdateCheck.newestRelease(json(release("android-v0.0.7-beta", size = 0)), current))
        assertNull(UpdateCheck.newestRelease(json(release("android-v0.0.6-beta")), current))
    }

    @Test
    fun nullReleaseNotesBecomeEmpty() {
        val json = json(release("android-v0.0.7-beta")).replace("\"body\":\"notes android-v0.0.7-beta\"", "\"body\":null")
        assertEquals("", UpdateCheck.newestRelease(json, "0.0.6-beta")!!.notes)
    }

    @Test
    fun readsSha256SumsFile() {
        val hash = "a".repeat(64)
        val sums = "${"b".repeat(64)}  other.apk\n${hash.uppercase()} *baba-tts-android-v0.0.7-beta.apk\n"
        assertEquals(hash, UpdateCheck.expectedSha256(sums, "baba-tts-android-v0.0.7-beta.apk"))
        assertNull(UpdateCheck.expectedSha256(sums, "missing.apk"))
        assertNull(UpdateCheck.expectedSha256("xyz  baba.apk", "baba.apk"))
        assertEquals(hash, UpdateCheck.expectedSha256("\uFEFF$hash  baba.apk", "baba.apk"))
    }

    private fun sha(bytes: ByteArray) = UpdateCheck.hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    @Test
    fun downloadKeepsFileOnlyWhenHashMatches() {
        val payload = ByteArray(200_000) { (it % 251).toByte() }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(Buffer().write(payload)))
            server.enqueue(MockResponse().setBody(Buffer().write(payload)))
            val dir = temp.newFolder("updates")
            val updater = AppUpdater()
            var last = 0L
            val file = updater.downloadVerified(server.url("/a.apk").toString(), payload.size.toLong(), sha(payload), dir) { done, _ -> last = done }
            assertEquals(payload.size.toLong(), last)
            assertTrue(file.readBytes().contentEquals(payload))

            try {
                updater.downloadVerified(server.url("/a.apk").toString(), payload.size.toLong(), "0".repeat(64), dir) { _, _ -> }
                fail("hash mismatch must fail")
            } catch (e: UpdateException) {
                assertEquals(R.string.update_error_hash, e.messageRes)
            }
            assertFalse(java.io.File(dir, "update.apk").exists())
        }
    }

    @Test
    fun downloadRejectsBodyLargerThanListed() {
        val payload = ByteArray(5000) { 1 }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(Buffer().write(payload)))
            try {
                AppUpdater().downloadVerified(server.url("/a.apk").toString(), 100, sha(payload), temp.newFolder("u")) { _, _ -> }
                fail("oversized body must fail")
            } catch (e: UpdateException) {
                assertEquals(R.string.update_error_hash, e.messageRes)
            }
        }
    }

    @Test
    fun parsesGithubLinkNextHeaderSafely() {
        val repoNext = "https://api.github.com/repos/${UpdateCheck.REPO}/releases?per_page=100&page=2"
        val idNext = "https://api.github.com/repositories/123456/releases?per_page=100&page=2"
        assertEquals(repoNext, UpdateCheck.nextPageUrl("""<$repoNext>; rel="next", <https://api.github.com/other>; rel="last""""))
        assertEquals(idNext, UpdateCheck.nextPageUrl("""<$idNext>; rel="next""""))
        assertNull(UpdateCheck.nextPageUrl("""<https://evil.example/releases?page=2>; rel="next""""))
        assertNull(UpdateCheck.nextPageUrl("""<https://api.github.com/repos/${UpdateCheck.REPO}/releases/123>; rel="next""""))
        assertNull(UpdateCheck.nextPageUrl("""<$repoNext>; rel="prev""""))
    }

    @Test
    fun findUpdateFollowsPaginationToFindAndroidRelease() {
        MockWebServer().use { server ->
            val page1Url = server.url("/repos/${UpdateCheck.REPO}/releases?per_page=100").toString()
            val page2Url = server.url("/repos/${UpdateCheck.REPO}/releases?per_page=100&page=2").toString()
            val allowedPrefix = server.url("/repos/${UpdateCheck.REPO}/releases").toString()

            server.enqueue(
                MockResponse()
                    .setHeader("Link", """<$page2Url>; rel="next"""")
                    .setBody(json(release("v0.9.0-beta")))
            )
            server.enqueue(
                MockResponse()
                    .setBody(json(release("android-v0.0.8-beta")))
            )

            val found = AppUpdater().findUpdate("0.0.7-beta", page1Url, allowedPrefix)!!
            assertEquals("0.0.8-beta", found.version)
            assertEquals(2, server.requestCount)
        }
    }
}
