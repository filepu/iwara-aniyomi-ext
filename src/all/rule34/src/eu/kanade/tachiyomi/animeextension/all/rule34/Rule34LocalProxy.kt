package eu.kanade.tachiyomi.animeextension.all.rule34

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 插件进程内的回环 HTTP 中转。
 *
 * 列表缩略图由 App 的图片加载器（Coil）加载、视频 / 图片播放走原生 mpv，二者都走系统 DNS，
 * 插件 OkHttp 的 [Rule34Dns] 管不到它们。于是把缩略图 / 媒体地址改写成
 * `http://127.0.0.1:<port>/p/<URLEncoder 编码的原始地址>`，由这里用带 [Rule34Dns] 的 OkHttp
 * 回源 api-cdn.rule34.xxx，并把 Range / 206 流式透传回去。
 */
internal object Rule34LocalProxy {
    private const val PREFIX = "/p/"
    private const val CONNECT_TIMEOUT_MS = 15_000L
    private const val READ_TIMEOUT_MS = 30_000L
    private const val MAX_HEAD_BYTES = 32 * 1024
    private const val BUFFER_SIZE = 64 * 1024

    private const val UPSTREAM_UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Mobile Safari/537.36"

    private val FORWARD_HEADERS = listOf(
        "Content-Type",
        "Content-Length",
        "Content-Range",
        "Accept-Ranges",
        "Last-Modified",
        "ETag",
        "Cache-Control",
    )

    private val executor: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "rule34-local-proxy").apply { isDaemon = true }
    }

    private val upstream: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(Rule34Dns)
            .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var listenPort: Int = 0

    /**
     * 把原始地址包装成回环地址；不是 rule34 的 http(s) 地址或启动失败时原样返回。
     */
    fun wrap(url: String): String {
        if (!isRule34HttpUrl(url)) return url
        return try {
            val port = ensureStarted()
            "http://127.0.0.1:$port$PREFIX" + URLEncoder.encode(url, "UTF-8").replace("+", "%20")
        } catch (_: Exception) {
            url
        }
    }

    private fun isRule34HttpUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        val rest = when {
            lower.startsWith("https://") -> url.substring(8)
            lower.startsWith("http://") -> url.substring(7)
            else -> return false
        }
        val host = rest.substringBefore('/').substringBefore('?').substringBefore('#')
            .substringBefore(':').lowercase(Locale.US)
        return host == "rule34.xxx" || host.endsWith(".rule34.xxx")
    }

    @Synchronized
    private fun ensureStarted(): Int {
        val current = serverSocket
        if (current != null && !current.isClosed) return listenPort
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 64)
        serverSocket = socket
        listenPort = socket.localPort
        Thread({ acceptLoop(socket) }, "rule34-local-proxy-accept").apply { isDaemon = true }.start()
        return listenPort
    }

    private fun acceptLoop(server: ServerSocket) {
        while (!server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: Exception) {
                if (server.isClosed) return
                runCatching { Thread.sleep(20) }
                continue
            }
            try {
                executor.execute { serve(client) }
            } catch (_: Exception) {
                runCatching { client.close() }
            }
        }
    }

    private fun serve(client: Socket) {
        var responseStarted = false
        try {
            client.soTimeout = CONNECT_TIMEOUT_MS.toInt()
            val input = BufferedInputStream(client.getInputStream())
            val head = readHead(input) ?: return
            val lines = head.split("\r\n")
            val requestLine = lines.firstOrNull().orEmpty().split(' ')
            if (requestLine.size < 2) {
                writeSimple(client, 400, "Bad Request")
                return
            }
            val method = requestLine[0].uppercase(Locale.US)
            val target = normalizeTarget(requestLine[1])
            if (method != "GET" && method != "HEAD") {
                writeSimple(client, 405, "Method Not Allowed")
                return
            }
            if (!target.startsWith(PREFIX)) {
                writeSimple(client, 404, "Not Found")
                return
            }
            val original = URLDecoder.decode(target.substring(PREFIX.length), "UTF-8")
            if (!isRule34HttpUrl(original)) {
                writeSimple(client, 403, "Forbidden")
                return
            }
            val range = lines.drop(1)
                .firstOrNull { it.startsWith("Range:", ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()
                .orEmpty()

            openUpstream(original, method, range).use { response ->
                val out = client.getOutputStream()
                out.write(buildResponseHead(response.code, response.headers).toByteArray(Charsets.ISO_8859_1))
                out.flush()
                responseStarted = true
                if (method != "HEAD") {
                    response.body.byteStream().use { source ->
                        source.copyTo(out, BUFFER_SIZE)
                    }
                    out.flush()
                }
            }
        } catch (_: Exception) {
            if (!responseStarted) runCatching { writeSimple(client, 502, "Bad Gateway") }
        } finally {
            runCatching { client.close() }
        }
    }

    /**
     * 回源媒体（原图 / 缩略图 / 样图 / 视频）。
     *
     * 直连实测：`api-cdn.rule34.xxx` 的 SNI 与 `wimg.rule34.xxx` 的 SNI 都会按 IP 间歇性被丢弃，
     * 只有 `api.rule34.xxx` 的 SNI 最稳；但同属 rule34.xxx 这一个 Cloudflare zone，
     * 用 SNI=api.rule34.xxx 配 `Host: api-cdn.rule34.xxx` 可以回源到 api-cdn 的图片服务器（实测 200）。
     * 所以按下列顺序逐个尝试，拿到 2xx 且不是 HTML 就返回：
     *  1. `https://api.rule34.xxx<path>` + `Host: api-cdn.rule34.xxx`（同区前置，主力）
     *  2. `https://wimg.rule34.xxx<path>`（住宅 IP 直连实测 200、无挑战）
     *  3. `https://api-cdn.rule34.xxx<path>`（SNI 未被干扰时最直接）
     */
    private fun openUpstream(original: String, method: String, range: String): Response {
        val parsed = original.toHttpUrlOrNull() ?: throw IllegalArgumentException("bad url")
        val pathAndQuery = parsed.encodedPath + (parsed.encodedQuery?.let { "?$it" } ?: "")
        val candidates = if (parsed.host.endsWith("rule34.xxx", ignoreCase = true)) {
            listOf(
                "https://api.rule34.xxx$pathAndQuery" to "api-cdn.rule34.xxx",
                "https://wimg.rule34.xxx$pathAndQuery" to null,
                "https://api-cdn.rule34.xxx$pathAndQuery" to null,
            )
        } else {
            listOf(original to null)
        }

        var last: Response? = null
        for ((target, hostHeader) in candidates) {
            val builder = Request.Builder()
                .url(target)
                .header("User-Agent", UPSTREAM_UA)
                .header("Accept", "*/*")
                .header("Accept-Encoding", "identity")
                .header("Referer", "https://rule34.xxx/")
            if (hostHeader != null) builder.header("Host", hostHeader)
            if (range.isNotEmpty()) builder.header("Range", range)
            val response = try {
                upstream.newCall(builder.method(method, null).build()).execute()
            } catch (_: Exception) {
                null
            } ?: continue

            val code = response.code
            val contentType = response.header("Content-Type").orEmpty().lowercase(Locale.US)
            val usable = (code in 200..299 && !contentType.startsWith("text/html")) || code == 304 || code == 416
            if (usable) {
                last?.close()
                return response
            }
            last?.close()
            last = response
        }
        return last ?: throw java.io.IOException("rule34 upstream failed")
    }

    private fun buildResponseHead(code: Int, headers: Headers): String = buildString {
        append("HTTP/1.1 ").append(code).append(' ').append(reasonPhrase(code)).append("\r\n")
        for (name in FORWARD_HEADERS) {
            val value = headers[name] ?: continue
            append(name).append(": ").append(value).append("\r\n")
        }
        append("Connection: close\r\n\r\n")
    }

    private fun reasonPhrase(code: Int): String = when (code) {
        200 -> "OK"
        206 -> "Partial Content"
        301 -> "Moved Permanently"
        302 -> "Found"
        304 -> "Not Modified"
        400 -> "Bad Request"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        416 -> "Range Not Satisfiable"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        else -> "Response"
    }

    private fun writeSimple(client: Socket, code: Int, reason: String) {
        val body = "$code $reason\n"
        val head = "HTTP/1.1 $code $reason\r\nContent-Type: text/plain\r\n" +
            "Content-Length: ${body.length}\r\nConnection: close\r\n\r\n"
        val out = client.getOutputStream()
        out.write((head + body).toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private fun normalizeTarget(raw: String): String {
        if (raw.startsWith("/")) return raw
        val scheme = raw.indexOf("://")
        if (scheme < 0) return raw
        val slash = raw.indexOf('/', scheme + 3)
        return if (slash < 0) "/" else raw.substring(slash)
    }

    private fun readHead(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        var last = 0
        while (buffer.size() < MAX_HEAD_BYTES) {
            val b = input.read()
            if (b < 0) return if (buffer.size() == 0) null else buffer.toString("ISO-8859-1")
            buffer.write(b)
            last = (last shl 8) or b
            if (last == 0x0D0A0D0A) break
        }
        return buffer.toString("ISO-8859-1")
    }
}
