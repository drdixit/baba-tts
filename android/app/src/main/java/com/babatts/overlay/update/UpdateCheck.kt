package com.babatts.overlay.update

import org.json.JSONArray
import java.util.Locale

/** A newer Android release found on GitHub. */
data class ReleaseInfo(
    val tag: String,
    val version: String,
    val apkName: String,
    val apkUrl: String,
    val apkSize: Long,
    val sumsUrl: String,
    val notes: String
)

/** Finds the newest Android release on GitHub and reads its checksum file. No Android APIs. */
object UpdateCheck {
    const val REPO = "drdixit/baba-tts"
    const val RELEASES_URL = "https://api.github.com/repos/$REPO/releases?per_page=100"
    const val MAX_RELEASE_PAGES = 10
    const val TAG_PREFIX = "android-v"
    const val SUMS_NAME = "SHA256SUMS.txt"
    const val MAX_APK_BYTES = 300L * 1024 * 1024
    const val MAX_SUMS_BYTES = 64L * 1024
    private const val DOWNLOAD_PREFIX = "https://github.com/$REPO/releases/download/"
    private const val RELEASES_API_PREFIX = "https://api.github.com/repos/$REPO/releases"
    private val REPO_ID_RELEASES = Regex("""^https://api\.github\.com/repositories/\d+/releases(?:\?.*)?$""")
    private val LINK_NEXT = Regex("""<([^>]+)>\s*;\s*[^,]*\brel="next"""")

    private val VERSION = Regex("""^(\d{1,6})\.(\d{1,6})\.(\d{1,6})(?:-[0-9A-Za-z.]+)?$""")
    private val SHA256 = Regex("^[0-9a-f]{64}$")

    /** `0.0.6-beta` -> [0, 0, 6]; null if it isn't a version. */
    fun parseVersion(version: String): List<Int>? =
        VERSION.matchEntire(version)?.groupValues?.drop(1)?.map { it.toInt() }

    /** Compares the numbers only; `0.0.6-beta` and `0.0.6` count as the same version. */
    fun isNewer(candidate: String, current: String): Boolean {
        val a = parseVersion(candidate) ?: return false
        val b = parseVersion(current) ?: return true
        for (i in a.indices) if (a[i] != b[i]) return a[i] > b[i]
        return false
    }

    fun apkNameFor(version: String) = "baba-tts-android-v$version.apk"

    /**
     * The newest published Android release newer than [currentVersion], or null if there is none.
     * A release only counts when it has exactly the expected APK and a checksum file, both served
     * from this repo's release downloads.
     */
    fun newestRelease(releasesJson: String, currentVersion: String): ReleaseInfo? {
        val releases = JSONArray(releasesJson)
        var best: ReleaseInfo? = null
        for (i in 0 until releases.length()) {
            val release = releases.optJSONObject(i) ?: continue
            if (release.optBoolean("draft", false)) continue
            val tag = release.optString("tag_name")
            if (!tag.startsWith(TAG_PREFIX)) continue
            val version = tag.removePrefix(TAG_PREFIX)
            if (parseVersion(version) == null || !isNewer(version, currentVersion)) continue
            if (best != null && !isNewer(version, best.version)) continue

            val assets = release.optJSONArray("assets") ?: continue
            val apkName = apkNameFor(version)
            var apkUrl: String? = null
            var apkSize = 0L
            var sumsUrl: String? = null
            for (j in 0 until assets.length()) {
                val asset = assets.optJSONObject(j) ?: continue
                val url = asset.optString("browser_download_url")
                if (url != "$DOWNLOAD_PREFIX$tag/${asset.optString("name")}") continue
                when (asset.optString("name")) {
                    apkName -> {
                        apkUrl = url
                        apkSize = asset.optLong("size", 0L)
                    }
                    SUMS_NAME -> sumsUrl = url
                }
            }
            if (apkUrl == null || sumsUrl == null || apkSize <= 0 || apkSize > MAX_APK_BYTES) continue
            best = ReleaseInfo(
                tag = tag,
                version = version,
                apkName = apkName,
                apkUrl = apkUrl,
                apkSize = apkSize,
                sumsUrl = sumsUrl,
                // Android's org.json turns a JSON null into the text "null".
                notes = if (release.isNull("body")) "" else release.optString("body").trim()
            )
        }
        return best
    }

    /** The SHA-256 listed for [fileName] in a `sha256sum`-style file, in lower case; null if absent. */
    fun expectedSha256(sums: String, fileName: String): String? {
        for (line in sums.lineSequence()) {
            val parts = line.trimStart('\uFEFF').trim().split(Regex("\\s+"), limit = 2)
            if (parts.size != 2) continue
            val name = parts[1].removePrefix("*")
            val hash = parts[0].lowercase(Locale.ROOT)
            if (name == fileName && SHA256.matches(hash)) return hash
        }
        return null
    }

    fun pickNewer(first: ReleaseInfo?, second: ReleaseInfo?): ReleaseInfo? {
        if (first == null) return second
        if (second == null) return first
        return if (isNewer(second.version, first.version)) second else first
    }

    /** Parses the `rel="next"` URL from a GitHub `Link` header if it points to the expected releases endpoint. */
    fun nextPageUrl(linkHeader: String?, allowedPrefix: String = RELEASES_API_PREFIX): String? {
        if (linkHeader.isNullOrBlank()) return null
        for (part in linkHeader.split(',')) {
            val match = LINK_NEXT.find(part) ?: continue
            val url = match.groupValues[1].trim()
            if (url == allowedPrefix ||
                url.startsWith("$allowedPrefix?") ||
                (allowedPrefix == RELEASES_API_PREFIX && REPO_ID_RELEASES.matches(url))
            ) {
                return url
            }
        }
        return null
    }

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
}
