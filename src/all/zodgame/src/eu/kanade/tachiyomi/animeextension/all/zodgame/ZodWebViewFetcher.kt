package eu.kanade.tachiyomi.animeextension.all.zodgame

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import keiyoushi.utils.applicationContext
import kotlinx.coroutines.CompletableDeferred
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException

/**
 * 通过一个隐藏的 WebView 在 zodgame.xyz 的同源页面里用 fetch() 请求接口。
 *
 * 站点有 Cloudflare 的浏览器指纹校验：同样的 UA 和 Cookie，OkHttp 会被发一个 JS 挑战页，
 * 而 WebView/Chromium 的请求能直接拿到 JSON。账号密码登录写入的 Cookie 和 WebView 共用，
 * 所以这里的 fetch 会自动带上登录态；挑战页也由 WebView 自己执行。
 *
 * 只在 OkHttp 拿到非 JSON/挑战页时兜底使用，平时仍然走 OkHttp。
 */
internal class ZodWebViewFetcher(
    private val baseUrl: String,
    private val userAgent: String,
    private val isChallenge: (String) -> Boolean,
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val mutex = Mutex()
    private val nextId = AtomicLong(0)
    private val pending = ConcurrentHashMap<String, CompletableDeferred<String>>()

    @Volatile
    private var webView: WebView? = null

    private val bridge = Bridge(pending)

    /**
     * 先尝试同源 fetch；如果 fetch 仍被挑战，再用 WebView 顶层导航打开同一个接口。
     * 顶层导航会像普通浏览一样执行 Cloudflare 的 JS 挑战，成功后页面正文就是 JSON。
     */
    suspend fun fetchJson(url: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): String? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        val fetchBudget = minOf(8_000L, timeoutMs / 3)
        val fetched = fetch(url, fetchBudget)
        if (fetched != null && fetched.trimStart().startsWith("{")) return fetched
        val remaining = deadline - SystemClock.elapsedRealtime()
        if (remaining <= 0) return fetched
        return fetchDocument(url, remaining)
    }

    /**
     * 顶层导航打开一个 HTML 页面，等页面真正出现 [ready] 里的内容后返回完整 outerHTML。
     * 用于电脑版帖子页（Discuz 桌面模板），避免依赖移动 API。
     */
    suspend fun fetchHtml(
        url: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        ready: (String) -> Boolean,
    ): String? = mutex.withLock {
        ensureWebView()
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var last: String? = null
        mainHandler.post {
            try {
                webView?.loadUrl(url)
            } catch (_: Throwable) {
                // 下次循环会超时。
            }
        }
        while (SystemClock.elapsedRealtime() < deadline) {
            delay(600)
            val current = currentUrl() ?: continue
            if (!sameTarget(current, url)) continue
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            val html = readHtmlOnce(minOf(3_000L, remaining))
            if (html != null) {
                last = html
                if (!isChallenge(html) && (ready(html) || html.contains("action=login"))) {
                    return@withLock html
                }
            }
        }
        last
    }

    suspend fun fetch(url: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): String? = mutex.withLock {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var last: String? = null
        var found: String? = null
        while (SystemClock.elapsedRealtime() < deadline) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            val body = try {
                fetchOnce(url, minOf(ONCE_TIMEOUT_MS, remaining))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            if (body != null) {
                last = body
                if (!isChallenge(body)) {
                    found = body
                    break
                }
            }
            delay(RETRY_DELAY_MS)
        }
        found ?: last
    }

    private suspend fun fetchOnce(url: String, timeoutMs: Long): String? {
        ensureWebView()
        val id = nextId.incrementAndGet().toString()
        val deferred = CompletableDeferred<String>()
        pending[id] = deferred
        val script = buildString {
            append("(function(){var id=").append(JSONObject.quote(id)).append(';')
            append("fetch(").append(JSONObject.quote(url))
            append(",{credentials:'include',cache:'no-store'})")
            append(".then(function(r){return r.text();})")
            append(".then(function(t){").append(BRIDGE_NAME).append(".onResult(id,t);})")
            append(".catch(function(e){").append(BRIDGE_NAME).append(".onError(id,String(e));});")
            append("})();")
        }
        mainHandler.post {
            val view = webView
            if (view == null) {
                pending.remove(id)?.completeExceptionally(IllegalStateException("WebView 不可用"))
            } else {
                try {
                    view.evaluateJavascript(script, null)
                } catch (e: Throwable) {
                    pending.remove(id)?.completeExceptionally(e)
                }
            }
        }
        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            pending.remove(id)
        }
    }

    private suspend fun fetchDocument(url: String, timeoutMs: Long): String? = mutex.withLock {
        ensureWebView()
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var last: String? = null
        mainHandler.post {
            try {
                webView?.loadUrl(url)
            } catch (_: Throwable) {
                // 下次循环会超时；这里不让主线程崩溃。
            }
        }
        while (SystemClock.elapsedRealtime() < deadline) {
            delay(600)
            val current = currentUrl() ?: continue
            if (!sameTarget(current, url)) continue
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            val body = readBodyOnce(minOf(2_000L, remaining))
            if (body != null) {
                last = body
                if (body.trimStart().startsWith("{")) return@withLock body
            }
        }
        last
    }

    private suspend fun currentUrl(): String? {
        val deferred = CompletableDeferred<String?>()
        mainHandler.post { deferred.complete(webView?.url) }
        return withTimeoutOrNull(1_000L) { deferred.await() }
    }

    private suspend fun readHtmlOnce(timeoutMs: Long): String? {
        val id = nextId.incrementAndGet().toString()
        val deferred = CompletableDeferred<String>()
        pending[id] = deferred
        val script = "(function(){var h='';try{h=document.documentElement?document.documentElement.outerHTML:'';}" +
            "catch(e){}" + BRIDGE_NAME + ".onResult(" + JSONObject.quote(id) + ",h);})();"
        mainHandler.post {
            val view = webView
            if (view == null) {
                pending.remove(id)?.completeExceptionally(IllegalStateException("WebView 不可用"))
            } else {
                try {
                    view.evaluateJavascript(script, null)
                } catch (e: Throwable) {
                    pending.remove(id)?.completeExceptionally(e)
                }
            }
        }
        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            pending.remove(id)
        }
    }

    private suspend fun readBodyOnce(timeoutMs: Long): String? {
        val id = nextId.incrementAndGet().toString()
        val deferred = CompletableDeferred<String>()
        pending[id] = deferred
        val script = "(function(){var b='';try{b=document.body?document.body.innerText:'';}catch(e){}" +
            BRIDGE_NAME + ".onResult(" + JSONObject.quote(id) + ",b);})();"
        mainHandler.post {
            val view = webView
            if (view == null) {
                pending.remove(id)?.completeExceptionally(IllegalStateException("WebView 不可用"))
            } else {
                try {
                    view.evaluateJavascript(script, null)
                } catch (e: Throwable) {
                    pending.remove(id)?.completeExceptionally(e)
                }
            }
        }
        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            pending.remove(id)
        }
    }

    private fun sameTarget(current: String, target: String): Boolean {
        val c = runCatching { current.toHttpUrl() }.getOrNull() ?: return false
        val t = runCatching { target.toHttpUrl() }.getOrNull() ?: return false
        return c.host.equals(t.host, ignoreCase = true) &&
            c.encodedPath == t.encodedPath &&
            c.queryParameter("module") == t.queryParameter("module") &&
            c.queryParameter("tid") == t.queryParameter("tid") &&
            c.queryParameter("version") == t.queryParameter("version")
    }

    private suspend fun ensureWebView() {
        if (webView != null) return
        withContext(Dispatchers.Main) {
            if (webView != null) return@withContext
            createWebView()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView() {
        val view = WebView(applicationContext)
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            userAgentString = userAgent
            cacheMode = WebSettings.LOAD_DEFAULT
            blockNetworkImage = true
        }
        runCatching {
            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(view, true)
            }
        }
        view.addJavascriptInterface(bridge, BRIDGE_NAME)
        view.webViewClient = object : WebViewClient() {
            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                if (this@ZodWebViewFetcher.webView === view) {
                    this@ZodWebViewFetcher.webView = null
                }
                view?.destroy()
                return true
            }
        }
        webView = view
        // 先打开一个同源的小页面，建立 zodgame.xyz 的 origin；之后才能用同源 fetch 带 Cookie 请求。
        view.loadUrl("$baseUrl/api/mobile/index.php?version=4&module=login")
    }

    private class Bridge(
        private val pending: ConcurrentHashMap<String, CompletableDeferred<String>>,
    ) {
        @JavascriptInterface
        fun onResult(id: String, body: String) {
            pending.remove(id)?.complete(body)
        }

        @JavascriptInterface
        fun onError(id: String, message: String) {
            pending.remove(id)?.completeExceptionally(IllegalStateException(message))
        }
    }

    private companion object {
        const val BRIDGE_NAME = "ZodWebViewBridge"
        const val DEFAULT_TIMEOUT_MS = 25_000L
        const val ONCE_TIMEOUT_MS = 6_000L
        const val RETRY_DELAY_MS = 700L
    }
}
