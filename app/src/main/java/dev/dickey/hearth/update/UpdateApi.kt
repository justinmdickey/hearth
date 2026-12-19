package dev.dickey.hearth.update

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/** What [UpdateManager] needs from the release server. Faked in tests. */
interface UpdateSource {
    suspend fun latest(): ReleaseInfo
    suspend fun download(info: ReleaseInfo, dir: File, progress: (done: Long, total: Long) -> Unit): File
}

/**
 * GitHub releases of one public repository. No credentials are sent. Asset URLs must be https and on GitHub's own hosts
 * (github.com, githubusercontent.com); a release body cannot steer the download somewhere else.
 */
class GitHubUpdateSource(
    private val client: OkHttpClient,
    private val repo: String = UpdateConfig.REPO,
    baseUrl: String = UpdateConfig.API_BASE,
    /** Always true in the app; tests talk to a local MockWebServer. */
    private val requireHttps: Boolean = true,
) : UpdateSource {
    private val base: HttpUrl = baseUrl.toHttpUrl().also { require(!requireHttps || it.isHttps) { "updates need https" } }

    override suspend fun latest(): ReleaseInfo = withContext(Dispatchers.IO) {
        val url = base.newBuilder().addPathSegments("repos/$repo/releases/latest").build()
        val info = ReleaseParser.parse(call(url) { it.body.string() })
            ?: throw UpdateException(UpdateException.Kind.BadRelease, "The newest release has no Hearth APK.")
        val code = info.metaUrl?.let { runCatching { ReleaseParser.versionCode(call(trusted(it)) { r -> r.body.string() }) }.getOrNull() }
        info.copy(versionCode = code)
    }

    override suspend fun download(info: ReleaseInfo, dir: File, progress: (Long, Long) -> Unit): File = withContext(Dispatchers.IO) {
        val shaUrl = info.sha256Url ?: throw UpdateException(UpdateException.Kind.NoChecksum, "This release has no .sha256 file, so it is not installed.")
        val expected = Checksum.parse(call(trusted(shaUrl)) { it.body.string() }, info.apkName)
            ?: throw UpdateException(UpdateException.Kind.NoChecksum, "The .sha256 file can't be read, so the update is not installed.")
        dir.mkdirs()
        dir.listFiles()?.forEach { it.delete() } // an older download is never reused
        val out = File(dir, info.apkName)
        val tmp = File(dir, info.apkName + ".part")
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        try {
            call(trusted(info.apkUrl)) { resp ->
                val len = resp.body.contentLength().takeIf { it > 0 } ?: info.apkSize
                resp.body.byteStream().use { input ->
                    tmp.outputStream().use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n); digest.update(buf, 0, n); total += n
                            progress(total, len)
                        }
                    }
                }
            }
            if (info.apkSize > 0 && total != info.apkSize) {
                throw UpdateException(UpdateException.Kind.SizeMismatch, "The download is the wrong size, so it was deleted.")
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (actual != expected) throw UpdateException(UpdateException.Kind.ChecksumMismatch, "The download does not match its sha256, so it was deleted.")
            if (!tmp.renameTo(out)) throw IOException("could not move the download into place")
            out
        } catch (t: Throwable) {
            tmp.delete(); out.delete()
            throw t
        }
    }

    private fun trusted(url: String): HttpUrl {
        val u = url.toHttpUrl()
        val sameAsBase = u.host == base.host && u.port == base.port
        val github = u.host == "github.com" || u.host.endsWith(".github.com") || u.host.endsWith(".githubusercontent.com")
        if (requireHttps && !u.isHttps || !(sameAsBase || (requireHttps && github))) {
            throw UpdateException(UpdateException.Kind.UntrustedHost, "The release points at ${u.host}, which is not GitHub. Not downloading.")
        }
        return u
    }

    private fun <T> call(url: HttpUrl, read: (okhttp3.Response) -> T): T {
        val req = Request.Builder().url(url).header("Accept", "application/vnd.github+json, */*").get().build()
        try {
            client.newCall(req).execute().use { resp ->
                when {
                    resp.code == 404 -> throw UpdateException(UpdateException.Kind.BadRelease, "No release found yet.")
                    resp.code == 403 || resp.code == 429 ->
                        throw UpdateException(UpdateException.Kind.RateLimit, "GitHub is limiting requests right now. Try again in a few minutes.")
                    !resp.isSuccessful -> throw UpdateException(UpdateException.Kind.Network, "GitHub answered with an error (HTTP ${resp.code}).")
                }
                return read(resp)
            }
        } catch (e: UpdateException) {
            throw e
        } catch (e: IOException) {
            throw UpdateException(UpdateException.Kind.Offline, OFFLINE)
        }
    }

    companion object {
        /** Offline, or the network switch for this app is off (GrapheneOS: Settings > Apps > Hearth > Permissions > Network). */
        const val OFFLINE = "Can't reach GitHub. Check that you are online and that Hearth is allowed to use the network (on GrapheneOS: Settings, Apps, Hearth, Permissions, Network)."
    }
}
