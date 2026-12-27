package eu.kanade.tachiyomi.animeextension.all.zodgame

import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/**
 * 接口 GET 被 Cloudflare 返回成 HTML/挑战脚本时，改由隐藏 WebView 重新请求并返回 JSON。
 * 主要用于图片代理（封面）和登录态校验，它们不走 ZodGame.getApi 的兜底逻辑。
 *
 * 只处理 zodgame.xyz 的 /api/mobile/index.php GET；POST、图片和其他站点原样放行。
 */
internal class ZodWebViewFallbackInterceptor(
    private val baseHost: String,
    private val hasLogin: () -> Boolean,
    private val fetchBlocking: (String, Long) -> String?,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!isTarget(request)) return chain.proceed(request)

        val response = chain.proceed(request)
        val contentType = response.body?.contentType()
        val bytes = response.use { it.body?.bytes() } ?: ByteArray(0)
        val text = String(bytes, Charsets.UTF_8).trimStart()
        if (text.startsWith("{") || !hasLogin()) return rebuild(response, bytes, contentType)

        val version = response.header("X-Zod-Api-Version")
            ?: request.url.queryParameter("version")
            ?: "4"
        val versions = buildList {
            add(version)
            if (request.url.queryParameter("module") == "viewthread" && version != "1") add("1")
        }
        for (candidate in versions) {
            val url = request.url.newBuilder().setQueryParameter("version", candidate).build()
            val body = fetchBlocking(url.toString(), if (versions.size > 1) 12_000L else 20_000L)
            if (body != null && body.trimStart().startsWith("{")) {
                return Response.Builder()
                    .request(request)
                    .protocol(response.protocol)
                    .code(200)
                    .message("OK")
                    .headers(
                        response.headers.newBuilder()
                            .removeAll("Content-Length")
                            .removeAll("Content-Encoding")
                            .removeAll("Content-Type")
                            .removeAll("X-Zod-Api-Version")
                            .removeAll("cf-mitigated")
                            .set("Content-Type", "application/json; charset=utf-8")
                            .set("X-Zod-Api-Version", candidate)
                            .build(),
                    )
                    .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            }
        }
        return rebuild(response, bytes, contentType)
    }

    private fun isTarget(request: Request): Boolean =
        request.method == "GET" &&
            request.url.host.equals(baseHost, ignoreCase = true) &&
            request.url.encodedPath == "/api/mobile/index.php"

    private fun rebuild(response: Response, bytes: ByteArray, contentType: MediaType?): Response =
        response.newBuilder().body(bytes.toResponseBody(contentType)).build()
}
