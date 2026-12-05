package com.babatts.overlay.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.StringRes
import androidx.core.content.pm.PackageInfoCompat
import com.babatts.overlay.R
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** An update step failed; [messageRes] says why in words the user understands. */
class UpdateException(@get:StringRes val messageRes: Int, cause: Throwable? = null) : Exception(cause)

/**
 * Checks GitHub for a newer release, downloads it, proves it is ours and hands it to Android's
 * installer. Every step is started by the user; nothing here runs on its own.
 * The blocking calls must run off the main thread.
 */
class AppUpdater(
    private val client: OkHttpClient = defaultClient()
) {
    @Volatile private var activeCall: Call? = null
    @Volatile private var cancelled = false

    val isCancelled: Boolean get() = cancelled

    fun cancel() {
        cancelled = true
        activeCall?.cancel()
    }

    /** The newest release newer than [currentVersion], or null when up to date. */
    fun findUpdate(currentVersion: String): ReleaseInfo? =
        findUpdate(currentVersion, UpdateCheck.RELEASES_URL, allowedNextPrefix = null)

    internal fun findUpdate(
        currentVersion: String,
        initialUrl: String,
        allowedNextPrefix: String? = null
    ): ReleaseInfo? {
        var nextUrl: String? = initialUrl
        var best: ReleaseInfo? = null
        val visited = HashSet<String>()
        for (page in 0 until UpdateCheck.MAX_RELEASE_PAGES) {
            val url = nextUrl ?: break
            if (!visited.add(url)) break
            val (json, linkHeader) = fetchTextWithLink(url, 2L * 1024 * 1024, R.string.update_error_check)
            val candidate = try {
                UpdateCheck.newestRelease(json, currentVersion)
            } catch (e: org.json.JSONException) {
                throw UpdateException(R.string.update_error_check, e)
            }
            best = UpdateCheck.pickNewer(best, candidate)
            nextUrl = if (allowedNextPrefix != null) {
                UpdateCheck.nextPageUrl(linkHeader, allowedNextPrefix)
            } else {
                UpdateCheck.nextPageUrl(linkHeader)
            }
        }
        return best
    }

    /**
     * Downloads the APK into [dir] and checks it against the release's SHA256SUMS.txt.
     * [onProgress] gets (bytes so far, total bytes).
     */
    fun download(release: ReleaseInfo, dir: File, onProgress: (Long, Long) -> Unit): File {
        val sums = fetchText(release.sumsUrl, UpdateCheck.MAX_SUMS_BYTES, R.string.update_error_download)
        val expected = UpdateCheck.expectedSha256(sums, release.apkName)
            ?: throw UpdateException(R.string.update_error_no_hash)
        return downloadVerified(release.apkUrl, release.apkSize, expected, dir, onProgress)
    }

    internal fun downloadVerified(
        url: String,
        size: Long,
        expectedSha256: String,
        dir: File,
        onProgress: (Long, Long) -> Unit
    ): File {
        dir.deleteRecursively()
        if (!dir.mkdirs()) throw UpdateException(R.string.update_error_download)
        val file = File(dir, "update.apk")
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            execute(url).use { response ->
                if (!response.isSuccessful) throw UpdateException(R.string.update_error_download)
                val body = response.body ?: throw UpdateException(R.string.update_error_download)
                var total = 0L
                body.byteStream().use { input ->
                    file.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (cancelled) throw UpdateException(R.string.update_cancelled)
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > size) throw UpdateException(R.string.update_error_hash)
                            digest.update(buffer, 0, read)
                            output.write(buffer, 0, read)
                            onProgress(total, size)
                        }
                    }
                }
                if (total != size) throw UpdateException(R.string.update_error_download)
            }
            if (UpdateCheck.hex(digest.digest()) != expectedSha256) {
                throw UpdateException(R.string.update_error_hash)
            }
            return file
        } catch (e: Exception) {
            file.delete()
            throw when {
                e is UpdateException -> e
                cancelled -> UpdateException(R.string.update_cancelled, e)
                else -> UpdateException(R.string.update_error_download, e)
            }
        }
    }

    private fun fetchText(url: String, maxBytes: Long, @StringRes error: Int): String =
        fetchTextWithLink(url, maxBytes, error).first

    private fun fetchTextWithLink(url: String, maxBytes: Long, @StringRes error: Int): Pair<String, String?> {
        try {
            execute(url).use { response ->
                val body = response.body
                if (!response.isSuccessful || body == null) throw UpdateException(error)
                val link = response.headers("Link").takeIf { it.isNotEmpty() }?.joinToString(",")
                val bytes = body.byteStream().use { it.readNBytesCompat(maxBytes + 1) }
                if (bytes.size > maxBytes) throw UpdateException(error)
                return String(bytes, Charsets.UTF_8) to link
            }
        } catch (e: IOException) {
            throw UpdateException(if (cancelled) R.string.update_cancelled else error, e)
        }
    }

    private fun execute(url: String): okhttp3.Response {
        if (cancelled) throw UpdateException(R.string.update_cancelled)
        val request = Request.Builder()
            .url(url)
            .header("Accept", if (url.startsWith("https://api.github.com/")) "application/vnd.github+json" else "*/*")
            .build()
        val call = client.newCall(request)
        activeCall = call
        // cancel() may have run before activeCall was set.
        if (cancelled) {
            call.cancel()
            throw UpdateException(R.string.update_cancelled)
        }
        return call.execute()
    }

    private fun java.io.InputStream.readNBytesCompat(limit: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (out.size() < limit) {
            if (cancelled) throw UpdateException(R.string.update_cancelled)
            val read = read(buffer, 0, minOf(buffer.size.toLong(), limit - out.size()).toInt())
            if (read < 0) break
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    companion object {
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            // Never follow a redirect from HTTPS down to HTTP.
            .followSslRedirects(false)
            .build()

        /**
         * Checks the downloaded APK before Android sees it: same app, a higher version, and signed
         * with the same key as the installed copy. Android checks the key again when installing.
         */
        fun verifyApk(context: Context, apk: File) {
            val pm = context.packageManager
            val archive = archiveInfo(pm, apk) ?: throw UpdateException(R.string.update_error_invalid)
            if (archive.packageName != context.packageName) throw UpdateException(R.string.update_error_invalid)
            val installed = try {
                pm.getPackageInfo(context.packageName, signingFlags())
            } catch (e: PackageManager.NameNotFoundException) {
                throw UpdateException(R.string.update_error_invalid, e)
            }
            if (PackageInfoCompat.getLongVersionCode(archive) <= PackageInfoCompat.getLongVersionCode(installed)) {
                throw UpdateException(R.string.update_error_not_newer)
            }
            val archiveSigners = signerDigests(archive)
            if (archiveSigners.isEmpty() || archiveSigners != signerDigests(installed)) {
                throw UpdateException(R.string.update_error_signature)
            }
        }

        /**
         * Starts Android's installer. The result arrives in [UpdateInstallReceiver].
         * Nothing is committed once [job] is cancelled.
         */
        fun install(context: Context, apk: File, job: AppUpdater) {
            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
                setSize(apk.length())
                // Android always asks the user to confirm, even where it could skip that.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                }
            }
            val sessionId = try {
                installer.createSession(params)
            } catch (e: Exception) {
                throw UpdateException(R.string.update_error_install, e)
            }
            try {
                installer.openSession(sessionId).use { session ->
                    session.openWrite("base.apk", 0, apk.length()).use { out ->
                        apk.inputStream().use { it.copyTo(out) }
                        session.fsync(out)
                    }
                    val intent = Intent(context, UpdateInstallReceiver::class.java)
                    var flags = PendingIntent.FLAG_UPDATE_CURRENT
                    // The installer adds its status and confirm screen to this intent.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) flags = flags or PendingIntent.FLAG_MUTABLE
                    val pending = PendingIntent.getBroadcast(context, sessionId, intent, flags)
                    if (job.isCancelled) throw UpdateException(R.string.update_cancelled)
                    session.commit(pending.intentSender)
                }
            } catch (e: Exception) {
                runCatching { installer.abandonSession(sessionId) }
                throw e as? UpdateException ?: UpdateException(R.string.update_error_install, e)
            } finally {
                apk.delete()
            }
        }

        /** Both flags: on some versions an APK file only gets its certificates read with GET_SIGNATURES. */
        @Suppress("DEPRECATION")
        private fun signingFlags(): Int =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
            } else {
                PackageManager.GET_SIGNATURES
            }

        @Suppress("DEPRECATION")
        private fun archiveInfo(pm: PackageManager, apk: File): PackageInfo? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(apk.path, PackageManager.PackageInfoFlags.of(signingFlags().toLong()))
            } else {
                pm.getPackageArchiveInfo(apk.path, signingFlags())
            }

        @Suppress("DEPRECATION")
        private fun signerDigests(info: PackageInfo): Set<String> {
            val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.signingInfo?.apkContentsSigners ?: info.signatures
            } else {
                info.signatures
            } ?: return emptySet()
            return signatures.map {
                UpdateCheck.hex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray()))
            }.toSet()
        }
    }
}
