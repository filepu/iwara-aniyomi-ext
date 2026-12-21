package aniyomi.lib.imgserver

import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.nanohttpd.protocols.http.IHTTPSession
import org.nanohttpd.protocols.http.NanoHTTPD
import org.nanohttpd.protocols.http.response.Response
import org.nanohttpd.protocols.http.response.Response.newFixedLengthResponse
import org.nanohttpd.protocols.http.response.Status
import java.io.ByteArrayInputStream
import java.io.IOException

/**
 * A tiny localhost HTTP server that re-serves remote images to the app's image loader.
 *
 * Some sites encrypt their cover images and decrypt them in the browser with a fixed
 * key, so the raw CDN bytes are not a decodable image and covers stay blank in Aniyomi.
 * The app's Coil image loader cannot be intercepted from an extension, but it can load
 * a normal URL, hence this server: the extension stores
 * `http://127.0.0.1:<port>/i/<base64url(remote)>` as the cover and the server does
 * fetch -> [transform] (e.g. AES decrypt) -> respond.
 */
class LocalImageServer(
    port: Int,
    private val client: OkHttpClient,
    private val userAgent: String,
    private val referer: String? = null,
    private val maxCacheEntries: Int = 32,
    private val accept: String = DEFAULT_ACCEPT,
    private val transform: (ByteArray) -> ByteArray? = { it },
    private val validateRemote: (String) -> Boolean = { true },
) : NanoHTTPD("127.0.0.1", port) {

    private val tag by lazy { javaClass.simpleName }

    private val cache = object : LinkedHashMap<String, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean =
            size > maxCacheEntries
    }

    val port: Int
        get() = getListeningPort()

    @Volatile
    private var running = false

    @Throws(IOException::class)
    fun startServer() {
        start()
        running = true
        Log.d(tag, "Local image server started on port $port")
    }

    fun stopServer() {
        runCatching { stop() }
        running = false
    }

    fun isRunning(): Boolean = running

    fun urlFor(remoteUrl: String): String? {
        if (!running) return null
        val encoded = Base64.encodeToString(
            remoteUrl.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
        return "http://127.0.0.1:$port/i/$encoded"
    }

    override fun handle(session: IHTTPSession): Response {
        val uri = session.uri ?: "/"
        if (uri == "/health") return newFixedLengthResponse(Status.OK, MIME_PLAINTEXT, "ok")
        if (!uri.startsWith(PATH_PREFIX)) {
            return newFixedLengthResponse(Status.NOT_FOUND, MIME_PLAINTEXT, "Not Found")
        }

        val encoded = uri.removePrefix(PATH_PREFIX).substringBefore('?').substringBefore('&')
        val remote = runCatching {
            String(
                Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING),
                Charsets.UTF_8,
            )
        }.getOrNull()

        if (remote.isNullOrBlank() || !remote.startsWith("http") || !validateRemote(remote)) {
            return newFixedLengthResponse(Status.BAD_REQUEST, MIME_PLAINTEXT, "bad image url")
        }

        val bytes = cached(remote)
            ?: return newFixedLengthResponse(Status.NOT_FOUND, MIME_PLAINTEXT, "fetch failed")

        val response = newFixedLengthResponse(
            Status.OK,
            mimeOf(bytes),
            ByteArrayInputStream(bytes),
            bytes.size.toLong(),
        )
        response.addHeader("Cache-Control", "public, max-age=86400")
        return response
    }

    private fun cached(remote: String): ByteArray? {
        synchronized(cache) { cache[remote]?.let { return it } }

        val plain = fetch(remote)?.let { transform(it) } ?: return null
        synchronized(cache) { cache[remote] = plain }
        return plain
    }

    private fun fetch(remote: String): ByteArray? = try {
        val builder = Request.Builder()
            .url(remote)
            .header("User-Agent", userAgent)
            .header("Accept", accept)
        referer?.let { builder.header("Referer", it) }

        client.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                Log.w(tag, "HTTP ${response.code} for $remote")
                null
            } else {
                response.body.bytes()
            }
        }
    } catch (e: Exception) {
        Log.w(tag, "fetch failed for $remote: ${e.message}")
        null
    }

    private fun mimeOf(bytes: ByteArray): String = when {
        bytes.size > 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> "image/jpeg"
        bytes.size > 8 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() -> "image/png"
        bytes.size > 12 && bytes.copyOfRange(0, 4).contentEquals("RIFF".toByteArray()) &&
            bytes.copyOfRange(8, 12).contentEquals("WEBP".toByteArray()) -> "image/webp"
        bytes.size > 3 && bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() -> "image/gif"
        else -> "application/octet-stream"
    }

    companion object {
        /** Fixed so cover URLs saved in the library keep working across app restarts. */
        const val DEFAULT_PORT = 18946
        const val DEFAULT_ACCEPT = "image/avif,image/webp,image/*,*/*;q=0.8"
        private const val PATH_PREFIX = "/i/"
    }
}

/**
 * Keeps one [LocalImageServer] alive for the lifetime of the extension instance.
 * Falls back to a random port when the preferred one is taken.
 */
class ImageServerManager(
    private val client: OkHttpClient,
    private val userAgent: String,
    private val referer: String? = null,
    private val preferredPort: Int = LocalImageServer.DEFAULT_PORT,
    private val accept: String = LocalImageServer.DEFAULT_ACCEPT,
    private val transform: (ByteArray) -> ByteArray? = { it },
    private val maxCacheEntries: Int = 32,
    private val validateRemote: (String) -> Boolean = { true },
) {
    private var server: LocalImageServer? = null

    @Synchronized
    fun ensureStarted(): LocalImageServer? {
        server?.takeIf { it.isRunning() }?.let { return it }

        for (port in intArrayOf(preferredPort, 0)) {
            try {
                val started = LocalImageServer(
                    port = port,
                    client = client,
                    userAgent = userAgent,
                    referer = referer,
                    maxCacheEntries = maxCacheEntries,
                    accept = accept,
                    transform = transform,
                    validateRemote = validateRemote,
                )
                started.startServer()
                server = started
                return started
            } catch (_: Throwable) {
                // port busy / server failed: try the next candidate
            }
        }
        return null
    }

    /** Returns a localhost URL for [remoteUrl], or null when the server is unavailable. */
    fun urlFor(remoteUrl: String): String? {
        if (remoteUrl.isBlank()) return null
        val running = ensureStarted() ?: return null
        return running.urlFor(remoteUrl)
    }
}
