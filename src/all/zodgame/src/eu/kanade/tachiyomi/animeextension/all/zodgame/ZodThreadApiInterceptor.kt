package eu.kanade.tachiyomi.animeextension.all.zodgame

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * ZodGame 的 viewthread 接口很重：列表封面、详情、剧集都会读它。
 * 短时间内打开太多帖子时，站点会临时把接口请求当成未登录（返回 to_login），过一会儿才恢复。
 *
 * 这个拦截器做两件事：
 * - 缓存成功的帖子 JSON，让封面和详情共用，重复打开不再请求站点；
 * - 串行限速，用户主动打开的详情优先于后台的封面请求。
 */
internal class ZodThreadApiInterceptor(
    baseUrl: String,
    private val sessionKey: () -> String,
) : Interceptor {

    private val baseHost: String = baseUrl.toHttpUrl().host
    private val limiter = PriorityLimiter(MIN_INTERVAL_MS)
    private val cache = ThreadCache(CACHE_TTL_MS, CACHE_MAX_ENTRIES)

    @Volatile
    private var coverPauseUntil = 0L

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val key = threadKey(request.url) ?: return chain.proceed(request)
        val cover = request.header("Accept")?.startsWith("image/") == true
        val session = sessionKey()

        cache.get(key, session)?.let { return it.toResponse(request) }
        if (cover && System.currentTimeMillis() < coverPauseUntil) {
            return pausedResponse(request)
        }

        limiter.acquire(highPriority = !cover)
        if (cover && System.currentTimeMillis() < coverPauseUntil) {
            return pausedResponse(request)
        }
        cache.get(key, session)?.let { return it.toResponse(request) }

        val response = chain.proceed(request)
        val contentType = response.body?.contentType()
        val bytes = response.use { it.body?.bytes() } ?: ByteArray(0)
        if (session.isNotEmpty() && isRateLimited(bytes)) {
            coverPauseUntil = System.currentTimeMillis() + COVER_PAUSE_MS
        }
        if (response.isSuccessful && isThreadPayload(bytes)) {
            cache.put(key, session, bytes, contentType)
        }
        return response.newBuilder()
            .body(bytes.toResponseBody(contentType))
            .build()
    }

    private fun threadKey(url: HttpUrl): String? {
        if (!url.host.equals(baseHost, ignoreCase = true)) return null
        if (url.encodedPath != "/api/mobile/index.php") return null
        if (url.queryParameter("module") != "viewthread") return null
        val tid = url.queryParameter("tid")?.trim().orEmpty()
        if (tid.isEmpty()) return null
        val page = url.queryParameter("page").orEmpty()
        return "$tid|$page"
    }

    private fun isThreadPayload(bytes: ByteArray): Boolean = runCatching {
        val root = JSONObject(String(bytes, Charsets.UTF_8))
        root.optJSONObject("Variables") != null &&
            root.optString("error").let { it.isEmpty() || it == "null" }
    }.getOrDefault(false)

    private fun isRateLimited(bytes: ByteArray): Boolean {
        val text = String(bytes, Charsets.UTF_8)
        if (text.trimStart().startsWith("{")) {
            return runCatching { JSONObject(text).optString("error") == "to_login" }.getOrDefault(false)
        }
        return text.contains("member.php?mod=logging", ignoreCase = true)
    }

    private fun pausedResponse(request: Request): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(503)
        .message("cover paused")
        .body(ByteArray(0).toResponseBody(null))
        .build()

    private class ThreadCache(
        private val ttlMs: Long,
        private val maxEntries: Int,
    ) {
        private class Entry(
            val bytes: ByteArray,
            val contentType: MediaType?,
            val savedAt: Long,
            val session: String,
        )

        private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)
        private var totalBytes = 0L

        @Synchronized
        fun get(key: String, session: String): ThreadResponse? {
            val entry = entries[key] ?: return null
            if (entry.session != session || System.currentTimeMillis() - entry.savedAt > ttlMs) {
                entries.remove(key)
                return null
            }
            return ThreadResponse(entry.bytes, entry.contentType)
        }

        @Synchronized
        fun put(key: String, session: String, bytes: ByteArray, contentType: MediaType?) {
            entries.remove(key)?.let { totalBytes -= it.bytes.size }
            if (bytes.size > MAX_ENTRY_BYTES) return
            entries[key] = Entry(bytes, contentType, System.currentTimeMillis(), session)
            totalBytes += bytes.size
            while (entries.size > maxEntries || totalBytes > MAX_TOTAL_BYTES) {
                val oldest = entries.entries.iterator().next()
                totalBytes -= oldest.value.bytes.size
                entries.remove(oldest.key)
            }
        }
    }

    private class ThreadResponse(
        private val bytes: ByteArray,
        private val contentType: MediaType?,
    ) {
        fun toResponse(request: Request): Response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", contentType?.toString() ?: "application/json; charset=utf-8")
            .body(bytes.toResponseBody(contentType))
            .build()
    }

    private class PriorityLimiter(private val intervalMs: Long) {
        private val lock = ReentrantLock()
        private val condition = lock.newCondition()
        private var nextAllowedNanos = System.nanoTime()
        private var highWaiting = 0

        fun acquire(highPriority: Boolean) {
            lock.withLock {
                if (highPriority) highWaiting++
                try {
                    while (true) {
                        val now = System.nanoTime()
                        if (now >= nextAllowedNanos && (highPriority || highWaiting == 0)) {
                            nextAllowedNanos = now + TimeUnit.MILLISECONDS.toNanos(intervalMs)
                            return
                        }
                        if (!highPriority && highWaiting > 0) {
                            condition.await(50, TimeUnit.MILLISECONDS)
                        } else if (now < nextAllowedNanos) {
                            condition.awaitNanos(nextAllowedNanos - now)
                        } else {
                            condition.await(50, TimeUnit.MILLISECONDS)
                        }
                    }
                } finally {
                    if (highPriority) highWaiting--
                    condition.signalAll()
                }
            }
        }
    }

    private companion object {
        const val MIN_INTERVAL_MS = 1_500L
        const val CACHE_TTL_MS = 10 * 60 * 1000L
        const val CACHE_MAX_ENTRIES = 32
        const val MAX_ENTRY_BYTES = 1_500_000
        const val MAX_TOTAL_BYTES = 12_000_000L
        const val COVER_PAUSE_MS = 20_000L
    }
}
