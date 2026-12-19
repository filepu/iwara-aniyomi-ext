package eu.kanade.tachiyomi.animeextension.all.mhh1

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.text.Html
import android.util.Base64
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.utils.addEditTextPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.delegate
import keiyoushi.utils.getPreferencesLazy
import okhttp3.CookieJar
import okhttp3.Headers
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * mhh1.com (萌幻之乡) — a WordPress resource board (新番 / 游戏 / 漫画 / 图集 / 音乐 …).
 *
 * Worth knowing before reading the code:
 *  - 这是资源站，帖子里给的是网盘 / PDF 包，没有在线播放也没有可翻页的漫画页。
 *  - 所以这里做成「只读浏览」：列表 + 详情（简介、封面、板块）+ 帖子里的预览图 / 预览 GIF，
 *    预览 GIF 可以直接当视频播放，其余图只能看一帧。
 *  - 下载区由主题的未公开接口生成，还需要登录（部分要积分），不在这里处理；
 *    想下载请用详情页右上角「在浏览器打开」原帖。
 *  - 全部数据都来自公开的 WordPress REST API (`/wp-json/wp/v2/posts`)，不需要登录态。
 */
@Source
abstract class MoeFantasy : AnimeHttpSource(), ConfigurableAnimeSource {

    override val supportsLatest: Boolean = true

    private val preferences by getPreferencesLazy()

    /** 站点对非浏览器客户端会跳到 /sign。通常用 Aniyomi 内置 WebView 登录即可共享 Cookie，这里只是手动兜底。 */
    private val cookiePref by preferences.delegate(PREF_COOKIE, "")

    private val autoSignPref by preferences.delegate(PREF_AUTO_SIGN, true)

    /** 站点的签到按钮如果是 JS 调用，抓不到链接时把那条地址填在这里，就能每天自动请求它。 */
    private val signUrlPref by preferences.delegate(PREF_SIGN_URL, "")

    private var lastSignPref by preferences.delegate(PREF_LAST_SIGN, 0L)

    private var signStatusPref by preferences.delegate(PREF_SIGN_STATUS, "")

    private var signStatusDetailPref by preferences.delegate(PREF_SIGN_DETAIL, "")

    private var signStatusPreference: Preference? = null

    /** 设置页的 Activity 上下文，手动签到时用它挂一个不可见的 WebView。 */
    private var hostContext: Context? = null

    /** 不使用 CookieJar，改用 CookieManager 的原始 Cookie 字符串，避免单个 Cookie 解析失败被丢掉。 */
    private val rawClient by lazy {
        client.newBuilder().cookieJar(CookieJar.NO_COOKIES).build()
    }

    private fun apiHeaders(): Headers {
        val builder = headers.newBuilder()
        cookiePref.takeIf { it.isNotBlank() }?.let { builder.set("Cookie", it) }
        return builder.build()
    }

    /** 被 sign 拦截时返回的是 HTML，而不是 JSON。 */
    private fun bodyOf(response: Response): String {
        val body = response.body.string()
        if (body.trimStart().startsWith("<")) throw Exception(SIGN_MESSAGE)
        return body
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        hostContext = screen.context
        screen.addEditTextPreference(
            key = PREF_COOKIE,
            default = "",
            title = "Cookie（可选）",
            summary = "一般不用填：在 Aniyomi 内置 WebView 登录后会自动共享 Cookie；被验证页拦住时可手动粘",
            dialogMessage = "Aniyomi WebView 里登录 www.mhh1.com 后通常无需填写；外部浏览器可复制整段 Cookie（含 wordpress_logged_in_…）",
        )
        screen.addSwitchPreference(
            key = PREF_AUTO_SIGN,
            default = true,
            title = "自动签到",
            summary = "每天第一次刷列表时自动签到（使用 WebView 里的登录态，或手动填的 Cookie）",
        )
        screen.addEditTextPreference(
            key = PREF_SIGN_URL,
            default = "",
            title = "签到地址（可选）",
            summary = "默认按站点配置自动获取，一般不用填；站点换地址或被拦时再改",
            dialogMessage = "形如 https://www.mhh1.com/wp-admin/admin-ajax.php?action=xxxxxxxx&type=goSign",
        )
        screen.addPreference(
            Preference(screen.context).apply {
                title = "立即签到"
                summary = "手动签一次，结果会弹提示"
                setOnPreferenceClickListener {
                    signNow()
                    true
                }
            },
        )
        val statusPreference = Preference(screen.context).apply {
            title = "上次签到结果"
            summary = signStatusPref.ifBlank { "还没有签到记录" }
            setOnPreferenceClickListener {
                val detail = signStatusDetailPref.ifBlank {
                    signStatusPref.ifBlank { "还没有签到记录" }
                }
                AlertDialog.Builder(screen.context)
                    .setTitle("上次签到结果")
                    .setMessage(detail)
                    .setPositiveButton("关闭", null)
                    .show()
                true
            }
        }
        signStatusPreference = statusPreference
        screen.addPreference(statusPreference)
    }

    // ============================== 签到 ==============================

    /**
     * 页面把站点配置放在一段混淆过的 base64 内联脚本里：
     *   var <随机名> = ["<17 位随机前缀><base64，其中 t 被替换成 .>"];
     * 配置里有 `requestUrl`（带 action 的 AJAX 地址）和 `customPointSignDaily.id`。
     * 先请求 requestUrl 拿到本次会话的 `_nonce`，再请求签到 action。
     * 站点旧版把 `_nonce=` 直接写在 HTML 里，现在没有了，所以旧写法会静默失败。
     */
    private fun performSign(useWebView: Boolean = false): SignResult {
        val debug = StringBuilder()
        val userAgent = webViewUserAgent()
        if (userAgent != USER_AGENT) {
            debug.append("UA：使用 WebView 默认 UA\n")
        }
        val home = runCatching { requestWithCookieInfo("$baseUrl/", userAgent) }.getOrNull()
            ?: return SignResult(false, "首页请求失败", debug.toString())
        val homeTitle = Jsoup.parse(home.body).title().ifBlank { "(无标题)" }
        debug.append("首页：HTTP ").append(home.code)
            .append("，地址 ").append(shortUrl(home.url))
            .append("，标题「").append(homeTitle).append("」\n")
        val config = parseSiteConfig(home.body)
            ?: return SignResult(false, "页面里没找到站点配置（可能被浏览器验证页拦住了）", debug.toString())

        val requestUrl = normalizeSiteUrl(config.optString("requestUrl"))
        val rawFetchUrl = config.optString("fetchUrl")
        val signId = config.optJSONObject("customPointSignDaily")?.optString("id")
            ?.takeIf { it.isNotBlank() }
        debug.append("配置：requestUrl=").append(if (requestUrl.startsWith("http")) "有" else "无")
            .append("，签到入口=").append(if (signId != null) "有" else "无")
            .append("，fetchUrl=").append(if (rawFetchUrl.startsWith("http")) "有" else "无")
            .append("\n")
        val fetchUrl = normalizeSiteUrl(rawFetchUrl)
            .takeIf { it.startsWith("http") }
            ?: "$baseUrl/wp-admin/admin-ajax.php"
        val custom = normalizeSiteUrl(signUrlPref)
            .takeIf { it.startsWith("http") }
        val endpoint = custom ?: signId?.let { "$fetchUrl?action=$it&type=goSign" }

        val stateResponse = requestUrl.takeIf { it.startsWith("http") }
            ?.let { runCatching { requestWithCookieInfo(it, userAgent) }.getOrNull() }
        val state = stateResponse?.let { runCatching { JSONObject(it.body) }.getOrNull() }
        val loggedIn = state?.optJSONObject("user")?.optBoolean("isLoggedIn")
        val nonce = state?.optString("_nonce").orEmpty()
        debug.append("requestUrl：HTTP ").append(stateResponse?.code ?: "-")
            .append("，地址 ").append(shortUrl(stateResponse?.url.orEmpty()))
            .append("，isLoggedIn=").append(loggedIn)
            .append("，_nonce=").append(if (nonce.isNotBlank()) "有" else "无")
            .append("\n")
        debug.append("Cookie：").append(cookieExpiryText()).append("\n")
        if (loggedIn == false) {
            // HTTP 请求无论如何站点都不认登录态时，用内置 WebView 的浏览器环境再试一次。
            if (useWebView && requestUrl.startsWith("http") && endpoint != null) {
                val webResult = runCatching { signViaWebView(requestUrl, endpoint, debug) }.getOrNull()
                if (webResult != null) return webResult
            }
            return SignResult(false, "未检测到登录状态（WebView 登录可能已过期，或 Cookie 没带上）", debug.toString())
        }

        val signEndpoint = endpoint
            ?: return SignResult(false, "站点没有返回签到入口（可能未登录，或站点已关闭签到）", debug.toString())
        val url = nonce.takeIf { it.isNotBlank() }?.let { withNonce(signEndpoint, it) } ?: signEndpoint

        val body = runCatching { requestWithCookie(url, userAgent) }.getOrNull()
            ?: return SignResult(false, "签到请求失败", debug.toString())
        val json = runCatching { JSONObject(body) }.getOrNull()
            ?: return SignResult(false, "签到接口返回了非 JSON（签到地址可能已过期）", debug.toString())
        val msg = json.optString("msg")
        val code = json.optInt("code", -1)
        if (code == 0 || msg.contains("已签到") || msg.contains("已簽到") || msg.contains("已经签到")) {
            return SignResult(true, msg.ifBlank { "签到成功" }, debug.toString())
        }
        return SignResult(false, msg.ifBlank { "服务器返回 code=$code" }, debug.toString())
    }

    /** 直接把 CookieManager 里的整段 Cookie 作为请求头发出，绕开 OkHttp 对单个 Cookie 的解析。 */
    private fun requestWithCookieInfo(url: String, userAgent: String = USER_AGENT): HttpText {
        val cookie = if (cookiePref.isNotBlank()) {
            cookiePref
        } else {
            runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull().orEmpty()
        }
        val requestHeaders = apiHeaders().newBuilder()
        requestHeaders.set("User-Agent", userAgent)
        requestHeaders.set("Accept", "*/*")
        if (cookie.isNotBlank()) requestHeaders.set("Cookie", cookie)
        return rawClient.newCall(GET(url, requestHeaders.build())).execute().use {
            HttpText(it.code, it.request.url.toString(), it.body.string())
        }
    }

    private fun requestWithCookie(url: String, userAgent: String = USER_AGENT): String =
        requestWithCookieInfo(url, userAgent).body

    private fun withNonce(url: String, nonce: String): String =
        if (url.contains("_nonce=")) {
            url.replace(NONCE_REGEX, "_nonce=$nonce")
        } else {
            "$url&_nonce=$nonce"
        }

    /**
     * 用内置 WebView 的真实浏览器环境请求站点：共享 CookieManager，但 UA、Sec-Fetch 等请求头
     * 和站点自己的 JS 都正常。HTTP 请求被站点判定未登录时，用它再验证/签到一次。
     *
     * WebView 用 robots.txt（几百字节、同源）作为页面，避免首页图片/脚本拖慢加载；结果写进
     * window 变量，再由主线程轮询，避免依赖某些机型不触发的 shouldOverrideUrlLoading。
     */
    private fun signViaWebView(requestUrl: String, endpoint: String, debug: StringBuilder): SignResult {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            debug.append("WebView 请求：不能从主线程启动\n")
            return SignResult(false, "无法启动 WebView（主线程）", debug.toString())
        }
        val context = appContext()
        if (context == null) {
            debug.append("WebView 请求：拿不到 Context\n")
            return SignResult(false, "拿不到 Context", debug.toString())
        }
        val activity = currentActivity()
        val script = buildString {
            append("(function(){")
            append("window.__dshSignResult='';")
            append("function finish(o){window.__dshSignResult=JSON.stringify(o);}")
            append("fetch(").append(JSONObject.quote(requestUrl))
            append(",{credentials:'same-origin',referrer:'").append(baseUrl).append("/'})")
            append(".then(function(r){return r.json();})")
            append(".then(function(state){")
            append("if(!state||!state.user||!state.user.isLoggedIn){finish({stage:'state',state:state});return;}")
            append("var nonce=(state&&state._nonce)||'';")
            append("var url=").append(JSONObject.quote(endpoint)).append(";")
            append("url+=(url.indexOf('?')>=0?'&':'?')+'_nonce='+encodeURIComponent(nonce);")
            append("return fetch(url,{credentials:'same-origin',referrer:'").append(baseUrl).append("/'}).then(function(r){")
            append("return r.text().then(function(t){finish({stage:'sign',code:r.status,body:t});});")
            append("});")
            append("})")
            append(".catch(function(e){finish({stage:'error',error:String(e)});});")
            append("})();")
        }
        val mainHandler = Handler(Looper.getMainLooper())
        val latch = CountDownLatch(1)
        val outcome = AtomicReference<JSONObject?>()
        val webViewRef = AtomicReference<WebView?>()
        val pageLoaded = AtomicBoolean(false)
        val closed = AtomicBoolean(false)
        val startError = AtomicReference<String?>()
        val deadline = System.currentTimeMillis() + 30_000
        mainHandler.post {
            try {
                val webView = WebView(activity ?: context)
                webViewRef.set(webView)
                webView.settings.javaScriptEnabled = true
                webView.settings.domStorageEnabled = true
                webView.settings.blockNetworkImage = true
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
                webView.isClickable = false
                webView.isFocusable = false
                webView.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (!pageLoaded.compareAndSet(false, true)) return
                        val currentView = view ?: return
                        currentView.evaluateJavascript(script, null)
                        lateinit var poll: Runnable
                        poll = Runnable {
                            if (closed.get() || outcome.get() != null) return@Runnable
                            if (System.currentTimeMillis() >= deadline) return@Runnable
                            runCatching {
                                currentView.evaluateJavascript("window.__dshSignResult||''") { raw ->
                                    val text = decodeJavascriptString(raw)
                                    if (text.isNotBlank()) {
                                        runCatching { JSONObject(text) }.getOrNull()?.let {
                                            outcome.set(it)
                                            latch.countDown()
                                        }
                                    } else if (System.currentTimeMillis() < deadline) {
                                        mainHandler.postDelayed(poll, 300)
                                    }
                                }
                            }
                        }
                        mainHandler.postDelayed(poll, 300)
                    }
                }
                if (activity != null) {
                    runCatching {
                        val content = activity.findViewById<ViewGroup>(android.R.id.content)
                        content.addView(webView, FrameLayout.LayoutParams(1, 1))
                        webView.alpha = 0f
                    }
                }
                webView.loadUrl("$baseUrl/robots.txt")
            } catch (t: Throwable) {
                startError.set(t.javaClass.simpleName + ": " + t.message)
                latch.countDown()
            }
        }
        val finished = latch.await(30, TimeUnit.SECONDS)
        mainHandler.post {
            closed.set(true)
            webViewRef.get()?.let { webView ->
                (webView.parent as? ViewGroup)?.removeView(webView)
                webView.destroy()
            }
        }
        startError.get()?.let {
            debug.append("WebView 启动失败：").append(it).append("\n")
            return SignResult(false, "WebView 启动失败", debug.toString())
        }
        if (!finished) {
            debug.append("WebView 请求超时（").append(if (pageLoaded.get()) "页面已加载，JS 未返回" else "页面未加载完")
                .append("）\n")
            return SignResult(false, "WebView 请求超时", debug.toString())
        }
        val result = outcome.get()
        if (result == null) {
            debug.append("WebView 没有返回结果\n")
            return SignResult(false, "WebView 没有返回结果", debug.toString())
        }
        when (result.optString("stage")) {
            "state" -> {
                val state = result.optJSONObject("state")
                val loggedIn = state?.optJSONObject("user")?.optBoolean("isLoggedIn")
                val nonce = state?.optString("_nonce").orEmpty()
                debug.append("WebView 请求：isLoggedIn=").append(loggedIn)
                    .append("，_nonce=").append(if (nonce.isNotBlank()) "有" else "无")
                    .append("\n")
                return SignResult(false, "未检测到登录状态（WebView 里也未登录）", debug.toString())
            }
            "sign" -> {
                val body = result.optString("body")
                val httpCode = result.optInt("code", -1)
                val json = runCatching { JSONObject(body) }.getOrNull()
                if (json == null) {
                    debug.append("WebView 签到：HTTP ").append(httpCode).append("，非 JSON\n")
                    return SignResult(false, "签到接口返回了非 JSON（签到地址可能已过期）", debug.toString())
                }
                val msg = json.optString("msg")
                val code = json.optInt("code", -1)
                val success = code == 0 ||
                    msg.contains("已签到") || msg.contains("已簽到") || msg.contains("已经签到")
                debug.append("WebView 签到：HTTP ").append(httpCode)
                    .append("，code=").append(code)
                    .append("，msg=").append(msg.ifBlank { "(空)" }).append("\n")
                return SignResult(
                    success,
                    msg.ifBlank { if (success) "签到成功" else "服务器返回 code=$code" },
                    debug.toString(),
                )
            }
            "error" -> {
                debug.append("WebView 请求失败：").append(result.optString("error")).append("\n")
                return SignResult(false, "WebView 请求失败", debug.toString())
            }
            else -> debug.append("WebView 返回了未知结果\n")
        }
        return SignResult(false, "WebView 没有返回结果", debug.toString())
    }

    /**
     * 解出页面里的站点配置；base64 前后各有随机垃圾字符，点号是站点把 t 替换后的结果。
     * 末尾垃圾不一定有几个，逐个裁掉 0~3 个再试（Android 的 Base64 不会像 Python 那样自己忽略）。
     */
    private fun parseSiteConfig(html: String): JSONObject? {
        val raw = SITE_CONFIG_REGEX.find(html)?.groupValues?.getOrNull(1) ?: return null
        var from = 0
        while (true) {
            val start = raw.indexOf("eyJ", from)
            if (start < 0) return null
            val encoded = raw.substring(start).replace('.', 't')
            for (trim in 0..3) {
                val candidate = if (trim == 0) encoded else encoded.dropLast(trim)
                val json = runCatching {
                    String(Base64.decode(candidate, Base64.DEFAULT), Charsets.UTF_8)
                }.getOrNull()
                if (json != null) {
                    runCatching { JSONObject(json) }.getOrNull()?.let { return it }
                }
            }
            from = start + 3
        }
    }

    private fun maybeDailySign() {
        if (!autoSignPref || !hasLoginCookie()) return
        val today = System.currentTimeMillis() / DAY_MS
        if (lastSignPref == today) return
        val result = runCatching { performSign(useWebView = false) }.getOrNull()
        if (result?.success == true) {
            lastSignPref = today
            recordSignStatus("成功：${result.message}", buildSignDetail(result))
            toast("签到：${result.message}")
        } else if (result != null) {
            recordSignStatus("失败：${result.message}", buildSignDetail(result))
        }
    }

    /** 手动 Cookie 或 Aniyomi WebView 登录后的 WordPress 登录 Cookie。 */
    private fun hasLoginCookie(): Boolean {
        if (cookiePref.isNotBlank()) return true
        val cookies = runCatching {
            CookieManager.getInstance().getCookie("$baseUrl/")
        }.getOrNull().orEmpty()
        return cookies.contains("wordpress_logged_in_")
    }

    private fun signNow() {
        toast("正在签到…")
        Thread {
            val result = runCatching { performSign(useWebView = true) }.getOrNull()
            val short = result?.let {
                (if (it.success) "成功：" else "失败：") + it.message
            } ?: "失败：网络异常"
            recordSignStatus(short, buildSignDetail(result))
            toast(
                when {
                    result == null -> "签到失败：网络异常"
                    result.success -> "签到：${result.message}"
                    else -> "签到失败：${result.message}"
                },
            )
        }.start()
    }

    private fun recordSignStatus(short: String, detail: String) {
        signStatusPref = short
        signStatusDetailPref = detail
        Handler(Looper.getMainLooper()).post {
            signStatusPreference?.summary = short
        }
    }

    private fun buildSignDetail(result: SignResult?): String = buildString {
        append("结果：")
        append(
            when {
                result == null -> "网络异常"
                result.success -> "成功，${result.message}"
                else -> "失败，${result.message}"
            },
        )
        append("\n\n")
        append("手填 Cookie：")
        append(if (cookiePref.isNotBlank()) "已填写" else "未填写")
        append("\n\n")
        val debug = result?.debug
        if (!debug.isNullOrBlank()) {
            append(debug)
            append("\n")
        }
        append("CookieManager（Aniyomi WebView 共享）：\n")
        append(cookieDiagnostics())
    }

    private fun cookieDiagnostics(): String {
        fun describe(url: String): String {
            val raw = runCatching { CookieManager.getInstance().getCookie(url) }
                .getOrNull().orEmpty()
            if (raw.isBlank()) return "无 Cookie"
            val names = raw.split(';')
                .map { it.substringBefore('=').trim() }
                .filter { it.isNotEmpty() }
            val login = names.any { it.startsWith("wordpress_logged_in_") }
            return "${names.size} 个（${if (login) "含" else "无"} wordpress_logged_in_）：" +
                names.joinToString(", ")
        }
        return "www.mhh1.com：${describe("$baseUrl/")}\n" +
            "mhh1.com：${describe("https://mhh1.com/")}"
    }

    /** 登录 Cookie 的过期时间；只显示有效期，不显示 Cookie 内容。 */
    private fun cookieExpiryText(): String {
        val raw = if (cookiePref.isNotBlank()) {
            cookiePref
        } else {
            runCatching { CookieManager.getInstance().getCookie("$baseUrl/") }.getOrNull().orEmpty()
        }
        val value = raw.split(';')
            .map { it.trim() }
            .firstOrNull { it.startsWith("wordpress_logged_in_") }
            ?.substringAfter('=', "")
            .orEmpty()
        if (value.isBlank()) return "无 wordpress_logged_in_"
        val decoded = runCatching { URLDecoder.decode(value, "UTF-8") }.getOrElse { value }
        val expiration = decoded.split('|').getOrNull(1)?.toLongOrNull()
            ?: return "无法解析登录 Cookie 有效期"
        val expiresAt = expiration * 1000
        val text = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(expiresAt))
        val remaining = expiresAt - System.currentTimeMillis()
        return if (remaining <= 0) {
            "登录 Cookie 已于 $text 过期"
        } else {
            "登录 Cookie 有效期至 $text（剩余 ${(remaining + 86_399_999) / 86_400_000} 天）"
        }
    }

    private fun appContext(): Context? = runCatching {
        Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication")
            .invoke(null) as? Context
    }.getOrNull()

    private fun currentActivity(): Activity? {
        var context = hostContext
        while (context != null) {
            if (context is Activity) return context
            context = (context as? ContextWrapper)?.baseContext
        }
        return null
    }

    /** evaluateJavascript 返回的是 JS 值的 JSON 文本；这里取出其中的字符串。 */
    private fun decodeJavascriptString(raw: String?): String {
        if (raw.isNullOrBlank() || raw == "null") return ""
        return runCatching {
            JSONTokener(raw).nextValue() as? String
        }.getOrNull().orEmpty()
    }

    /** Aniyomi 内置 WebView 的默认 UA；站点如果校验登录会话的 UA，就必须用它。 */
    private fun webViewUserAgent(): String {
        val context = appContext() ?: return USER_AGENT
        return runCatching { WebSettings.getDefaultUserAgent(context) }.getOrDefault(USER_AGENT)
    }

    private fun normalizeSiteUrl(url: String): String {
        val trimmed = url.trim()
        return when {
            trimmed.startsWith("https://mhh1.com") ->
                "https://www.mhh1.com" + trimmed.removePrefix("https://mhh1.com")
            trimmed.startsWith("http://mhh1.com") ->
                "https://www.mhh1.com" + trimmed.removePrefix("http://mhh1.com")
            else -> trimmed
        }
    }

    private fun shortUrl(url: String): String {
        if (url.isBlank()) return "-"
        return runCatching {
            val uri = URI(url)
            (uri.host ?: "-") + (uri.path ?: "")
        }.getOrDefault(url.take(60))
    }

    private fun toast(message: String) {
        val context = appContext() ?: return
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }

    /** 站点的 WP REST API 挡非浏览器 UA（Cloudflare 会直接 403）。 */
    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", USER_AGENT)
        .set("Referer", "$baseUrl/")
        .set("Accept", "application/json, text/plain, */*")

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        BoardFilter(),
    )

    // ============================== Catalogue ==============================

    private fun listUrl(page: Int, board: Int, query: String?, orderBy: String): String = buildString {
        append(baseUrl)
        append("/wp-json/wp/v2/posts")
        append("?page=").append(page)
        append("&per_page=").append(PAGE_SIZE)
        append("&orderby=").append(orderBy)
        append("&order=desc")
        if (board > 0) append("&categories=").append(board)
        if (!query.isNullOrBlank()) append("&search=").append(encode(query))
        append("&_embed=wp:featuredmedia")
        append("&_fields=").append(FIELDS)
    }

    override fun popularAnimeRequest(page: Int): Request =
        GET(listUrl(page, 0, null, "modified"), apiHeaders())

    override fun popularAnimeParse(response: Response): AnimesPage = parseList(response)

    override fun latestUpdatesRequest(page: Int): Request =
        GET(listUrl(page, 0, null, "date"), apiHeaders())

    override fun latestUpdatesParse(response: Response): AnimesPage = parseList(response)

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val board = boardOf(filters)
        val url = if (query.isBlank()) {
            listUrl(page, board, null, "date")
        } else {
            listUrl(page, board, query, "date")
        }
        return GET(url, apiHeaders())
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseList(response)

    private fun parseList(response: Response): AnimesPage {
        runCatching { maybeDailySign() }
        val body = bodyOf(response)
        val array = runCatching { JSONArray(body) }.getOrElse { JSONArray() }
        val animes = (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.toSAnime()
        }
        val page = response.request.url.queryParameter("page")?.toIntOrNull() ?: 1
        val total = response.headers["X-WP-TotalPages"]?.toIntOrNull() ?: page
        return AnimesPage(animes, page < total)
    }

    // ============================== Details ==============================

    /**
     * Aniyomi 的「在浏览器打开」用的是 `getAnimeUrl()`，而它返回的就是**这次详情请求的地址**。
     * 所以这里必须请求帖子网页（而不是 wp-json 接口），否则 WebView 里会是一堆 JSON。
     * 网页本身只用来兜底，数据仍然走接口。
     */
    override fun animeDetailsRequest(anime: SAnime): Request =
        GET("$baseUrl/${idOf(anime.url)}.html", apiHeaders())

    override fun animeDetailsParse(response: Response): SAnime {
        val id = idOf(response.request.url.toString())
        val data = runCatching { fetchPost(id) }.getOrNull()

        if (data != null) {
            val anime = data.toSAnime() ?: throw Exception("萌幻之乡：详情接口缺少编号")
            val html = data.optJSONObject("content")?.optString("rendered").orEmpty()
            anime.description = buildDescription(html, data.optString("link"))
            if (anime.thumbnail_url.isNullOrBlank()) anime.thumbnail_url = firstMedia(html)
            return anime
        }

        // 接口不通（被 sign 拦 / 需要登录）时，退回解析刚拿到的帖子网页
        val document = runCatching { response.asJsoup() }.getOrNull()
            ?: throw Exception("萌幻之乡：详情页打不开")
        val title = document.selectFirst("meta[property=og:title]")?.attr("content")
            ?.substringBefore(" – ")
            ?.ifBlank { null }
            ?: document.selectFirst("h1")?.text()
            ?: throw Exception("萌幻之乡：详情页解析失败")
        return SAnime.create().apply {
            setUrlWithoutDomain("/$id.html")
            this.title = title
            author = authorOf(title)
            thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")
            description = buildDescription(document.selectFirst(ARTICLE_SELECTOR)?.html().orEmpty(), "$baseUrl/$id.html")
            status = SAnime.COMPLETED
        }
    }

    override fun episodeListRequest(anime: SAnime): Request = GET(postUrl(anime.url), apiHeaders())

    override fun episodeListParse(response: Response): List<SEpisode> {
        val body = bodyOf(response)
        val data = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val html = data.optJSONObject("content")?.optString("rendered").orEmpty()

        val episodes = mediaUrls(html).mapIndexed { index, url ->
            SEpisode.create().apply {
                this.url = url
                name = "预览 ${index + 1}"
                episode_number = (index + 1).toFloat()
            }
        }

        // Aniyomi 把传过去的顺序当作 sourceOrder，默认排序从尾部往前取，
        // 所以倒着传，显示时才是「预览 1」在最上面。
        return episodes.sortedByDescending { it.episode_number }
    }

    // ============================== Playback ==============================

    override fun seasonListRequest(anime: SAnime): Request =
        throw UnsupportedOperationException("萌幻之乡：没有分季")

    override fun seasonListParse(response: Response): List<SAnime> = emptyList()

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> = listOf(
        Hoster(hosterName = NAME, hosterUrl = episode.url),
    )

    // Unused: getHosterList / getVideoList 直接接管播放流程。
    override fun hosterListParse(response: Response): List<Hoster> =
        throw UnsupportedOperationException("萌幻之乡：预览图不走解析流程")

    override fun videoListParse(response: Response, hoster: Hoster): List<Video> =
        throw UnsupportedOperationException("萌幻之乡：预览图不走解析流程")

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        if (url.isBlank()) throw Exception("萌幻之乡：这一项没有预览地址")
        return listOf(Video(videoUrl = url, videoTitle = titleOf(url), headers = headers))
    }

    // ============================== Helpers ==============================

    private fun fetchPost(id: String): JSONObject {
        val body = client.newCall(GET(postApiUrl(id), apiHeaders())).execute().use { bodyOf(it) }
        return JSONObject(body).optJSONObject("data") ?: JSONObject(body)
    }

    private fun postApiUrl(id: String): String =
        "$baseUrl/wp-json/wp/v2/posts/$id?_embed=wp:featuredmedia&_fields=$DETAIL_FIELDS"

    private fun postUrl(url: String): String =
        "$baseUrl/wp-json/wp/v2/posts/${idOf(url)}?_embed=wp:featuredmedia&_fields=$DETAIL_FIELDS"

    private fun JSONObject.toSAnime(): SAnime? {
        val id = optInt("id", 0)
        if (id <= 0) return null

        val html = optJSONObject("content")?.optString("rendered").orEmpty()
        val title = plain(optJSONObject("title")?.optString("rendered")).ifBlank { "无标题" }

        return SAnime.create().apply {
            // 用帖子的正式固定链接（`/937643.html`），「在浏览器打开」才会落到网页而不是接口
            setUrlWithoutDomain("/$id.html")
            this.title = title
            author = authorOf(title)
            thumbnail_url = coverOf(this@toSAnime) ?: firstImage(html)
            description = plain(optJSONObject("excerpt")?.optString("rendered"))
            genre = categoriesOf(this@toSAnime).joinToString(", ").ifBlank { null }
            status = SAnime.COMPLETED
        }
    }

    private fun coverOf(post: JSONObject): String? {
        val media = post.optJSONObject("_embedded")
            ?.optJSONArray("wp:featuredmedia")
            ?.optJSONObject(0)
        return media?.optString("source_url")?.takeIf { it.isNotBlank() }
            ?: media?.optJSONObject("media_details")
                ?.optJSONObject("sizes")
                ?.optJSONObject("full")
                ?.optString("source_url")
                ?.takeIf { it.isNotBlank() }
    }

    private fun categoriesOf(post: JSONObject): List<String> {
        val ids = post.optJSONArray("categories") ?: return emptyList()
        return (0 until ids.length()).mapNotNull { CATEGORY_NAMES[ids.optInt(it, 0)] }.distinct()
    }

    /** 帖子里的预览图 / 预览 GIF / 预览视频，按出现顺序去重。 */
    private fun mediaUrls(html: String): List<String> {
        if (html.isBlank()) return emptyList()
        val doc = runCatching { Jsoup.parse(html) }.getOrNull() ?: return emptyList()

        val urls = mutableListOf<String>()
        doc.select("img[src]").forEach { element ->
            val url = element.absUrl("src").ifBlank { element.attr("src") }
            if (isMedia(url)) urls.add(url)
        }
        doc.select("a[href]").forEach { element ->
            val url = element.absUrl("href").ifBlank { element.attr("href") }
            if (isPlayable(url)) urls.add(url)
        }
        return urls.distinct()
    }

    private fun firstImage(html: String): String? {
        if (html.isBlank()) return null
        val match = IMG_REGEX.find(html) ?: return null
        val url = match.groupValues[1]
        return url.takeIf { it.startsWith("http") && isMedia(it) }
    }

    private fun firstMedia(html: String): String? = mediaUrls(html).firstOrNull()

    private fun isMedia(url: String): Boolean =
        MEDIA_EXTENSIONS.any { url.contains(it, ignoreCase = true) }

    private fun isPlayable(url: String): Boolean =
        PLAYABLE_EXTENSIONS.any { url.contains(it, ignoreCase = true) }

    private fun titleOf(url: String): String = when {
        url.contains(".gif", true) -> "预览 GIF"
        url.contains(".mp4", true) || url.contains(".webm", true) -> "预览视频"
        else -> "预览图"
    }

    /**
     * 标题形如「【3D动画/无修正】TY98 大佬 26.11 作品」。
     * 取分类标签（最后一个 `】`）之后到「大佬」之前的整段作为作者，
     * 这样「TY98」「ソクラテス」「Mr. No Face」「儒宅 Ruzhai」都能取全。
     */
    private fun authorOf(title: String): String? {
        val marker = title.indexOf("大佬")
        if (marker <= 0) return null
        val head = title.substring(0, marker)
        val segment = if (head.contains("】")) head.substringAfterLast("】") else head
        val name = segment.trim().trim('【', '】', '[', ']', ' ', '\u3000')
        return name.takeIf { it.isNotBlank() && it.length <= 40 }
    }

    private fun buildDescription(html: String, link: String): String {
        val text = plain(html)
        val body = if (text.length > DESCRIPTION_LIMIT) {
            text.take(DESCRIPTION_LIMIT) + "…"
        } else {
            text
        }
        return buildString {
            append(body)
            if (link.isNotBlank()) {
                append("\n\n原帖：").append(link)
            }
            append("\n（下载链接在站点里，需要登录后自行获取）")
        }.trim()
    }

    private fun plain(html: String?): String {
        if (html.isNullOrBlank()) return ""
        val text = runCatching {
            Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY).toString()
        }.getOrElse { html }
        return text
            .replace(Regex("""(?:[.。]\s*){3,}"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun boardOf(filters: AnimeFilterList): Int {
        val index = (filters.getOrNull(0) as? BoardFilter)?.state ?: 0
        return BOARD_IDS.getOrNull(index) ?: 0
    }

    private fun idOf(url: String): String {
        val last = url.substringBefore("?").trimEnd('/').substringAfterLast('/')
        return ID_REGEX.find(last)?.value ?: last
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private data class SignResult(val success: Boolean, val message: String, val debug: String = "")

    private data class HttpText(val code: Int, val url: String, val body: String)

    private class BoardFilter : AnimeFilter.Select<String>("板块", BOARD_NAMES)

    companion object {
        private const val NAME = "萌幻之乡"
        private const val ARTICLE_SELECTOR = "article, .inn-singular__post__content"
        private const val PREF_COOKIE = "cookie"
        private const val PREF_AUTO_SIGN = "auto_sign"
        private const val PREF_LAST_SIGN = "last_sign_day"
        private const val PREF_SIGN_URL = "sign_url"
        private const val PREF_SIGN_STATUS = "sign_status"
        private const val PREF_SIGN_DETAIL = "sign_detail"
        private val SITE_CONFIG_REGEX = Regex("""var\s+[A-Za-z0-9_]+\s*=\s*\["([A-Za-z0-9+/=.]{500,})"\]""")
        private val NONCE_REGEX = Regex("""_nonce=[0-9a-fA-F]+""")
        private const val DAY_MS = 86_400_000L
        private const val SIGN_MESSAGE =
            "萌幻之乡：站点返回了浏览器验证页（/sign）。请先在 Aniyomi 的 WebView 里登录，或稍后再试。"

        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val PAGE_SIZE = 20
        private const val DESCRIPTION_LIMIT = 1500

        // `_links` 必须一起要，否则 WP 不会把 `_embedded.wp:featuredmedia` 塞进来；
        // `content` 也在列表里取一份，很多帖子没有特色图，用正文第一张图当封面。
        private const val FIELDS = "id,link,title,date,excerpt,content,featured_media,categories,_links,_embedded"
        private const val DETAIL_FIELDS = "id,link,title,date,content,excerpt,featured_media,categories,_links,_embedded"

        private val ID_REGEX = Regex("""\d{1,19}""")
        private val IMG_REGEX = Regex("""<img[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val MEDIA_EXTENSIONS = listOf(".jpg", ".jpeg", ".png", ".webp", ".gif", ".mp4", ".webm")
        private val PLAYABLE_EXTENSIONS = listOf(".gif", ".mp4", ".webm", ".m3u8")

        /** Index order matches [BOARD_IDS]; 0 = 全部板块。 */
        private val BOARD_NAMES = arrayOf(
            "全部", "和谐物", "游戏", "新番动画", "连载新番", "完结新番", "OVA/剧场版",
            "2.5D/3D动画", "3D同人动画", "里番合集", "MMD", "图集（R18）", "画集", "萌图壁纸",
            "pixiv", "P站周榜", "漫画单行本", "漫画同人本", "汉化漫画", "正常向漫画",
            "3D游戏", "汉化GAL", "未汉化GAL", "RPG/养成/SLG", "轻小说", "音乐", "同人声音",
            "动画音乐", "Cosplay", "AI分区",
        )

        private val BOARD_IDS = intArrayOf(
            0, 58, 5, 3, 31, 32, 33,
            498, 1639, 61, 777, 8467, 564, 26,
            766, 433, 63, 64, 563, 4,
            82, 551, 552, 73, 170, 6, 14,
            23, 24, 234,
        )

        /** Category id -> display name, shared by the board filter and [categoriesOf]. */
        private val CATEGORY_NAMES = mapOf(
            3 to "新番动画", 31 to "连载新番", 32 to "完结新番", 33 to "OVA/剧场版",
            498 to "2.5D/3D动画", 1639 to "3D同人动画", 61 to "里番合集", 59 to "最新里番",
            777 to "MMD", 34 to "MV/PV/特典", 35 to "BDRIP/DVDRIP",
            8467 to "图集（R18）", 564 to "画集", 26 to "萌图壁纸", 766 to "pixiv", 433 to "P站周榜",
            63 to "漫画单行本", 64 to "漫画同人本", 563 to "汉化漫画", 4 to "正常向漫画",
            18 to "未汉化漫画", 58 to "和谐物",
            5 to "游戏", 82 to "3D游戏", 551 to "汉化GAL", 552 to "未汉化GAL",
            73 to "RPG/养成/SLG", 1448 to "新作介绍", 3824 to "下月新作介绍", 30 to "游戏CG",
            170 to "轻小说", 1587 to "完本", 1588 to "连载中",
            6 to "音乐", 14 to "同人声音", 23 to "动画音乐", 162 to "游戏音乐", 21 to "精选推荐",
            24 to "Cosplay", 13 to "三次元", 1 to "手办/周边", 234 to "AI分区",
            18812 to "AI图片", 18811 to "AI视频", 18810 to "AI技术分享",
        )
    }
}
