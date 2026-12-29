package eu.kanade.tachiyomi.animeextension.all.zodgame

import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.text.Html
import android.text.InputType
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import aniyomi.lib.imgserver.ImageServerManager
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addEditTextPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.applicationContext
import keiyoushi.utils.delegate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.CacheControl
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * ZodGame 论坛只读浏览源。
 *
 * - 「热门 / 最近更新」把所有资源相关版块按发帖时间翻到一周前，只保留新发布的主题，
 *   再在本地按回复数 / 最后回复时间排序；高流量版块最多取最新 3 页，避免刷新一次抓取几十页。
 * - 搜索和版块浏览使用 Discuz 的移动端 JSON 接口，比解析桌面 HTML 更快也更稳定。
 * - 支持每日自动签到和设置页手动签到；登录默认使用 WebView 的登录状态。
 * - 设置里可选填账号密码：通过站点验证码登录后把 Cookie 写回 WebView（密码只存在本机设置里）。
 * - 登录态与 Cloudflare 验证由 Aniyomi 的 WebView 共享；在 WebView 里打开 zodgame.xyz
 *   登录后回来刷新即可。站点会把会话和 User-Agent 绑定，所以请求必须使用 WebView 的 UA。
 * - 帖子右侧「在 WebView 打开」可查看附件、网盘链接、付费或需回复的隐藏内容。
 * - 首帖图片 / GIF 会列在剧集里；列表封面由本机图片代理异步解析首帖首图。
 */
@Source
class ZodGame(
    override val lang: String,
    override val id: Long,
) : AniSource(),
    ConfigurableAnimeSource {

    override val name = "ZodGame"
    override val baseUrl = "https://zodgame.xyz"
    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private val autoSignPref by preferences.delegate(PREF_AUTO_SIGN, true)
    private var lastSignPref by preferences.delegate(PREF_LAST_SIGN, 0L)
    private var signStatusPref by preferences.delegate(PREF_SIGN_STATUS, "")
    private var signDetailPref by preferences.delegate(PREF_SIGN_DETAIL, "")
    private var signStatusPreference: Preference? = null
    private val signRunning = AtomicBoolean(false)
    private val signLock = Any()

    private var loginUserPref by preferences.delegate(PREF_LOGIN_USER, "")
    private var loginPassPref by preferences.delegate(PREF_LOGIN_PASS, "")
    private var loginStatusPref by preferences.delegate(PREF_LOGIN_STATUS, "")
    private var loginDetailPref by preferences.delegate(PREF_LOGIN_DETAIL, "")
    private var loginStatusPreference: Preference? = null
    private val loginRunning = AtomicBoolean(false)

    /** ZodGame 会把登录会话与 WebView 的 UA 绑定，默认 UA 从系统 WebView 获取。 */
    private val webViewUserAgent: String by lazy {
        runCatching { WebSettings.getDefaultUserAgent(applicationContext) }
            .getOrDefault(FALLBACK_USER_AGENT)
    }

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val imageClient: OkHttpClient by lazy {
        client.newBuilder()
            .cookieJar(webViewCookieJar)
            .addInterceptor(
                ZodWebViewFallbackInterceptor(
                    baseHost = "zodgame.xyz",
                    hasLogin = ::hasLoginCookie,
                    fetchBlocking = ::fetchViaWebViewBlocking,
                ),
            )
            .callTimeout(IMAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    /**
     * 直连：系统 DNS 对 zodgame.xyz 返回被污染的假 IP，改用 Cloudflare 边缘；
     * CF 边缘对 HTTP/2 一律弹 `Just a moment...` 挑战、对 HTTP/1.1 放行（实测 200 JSON），
     * 所以这里限制协议为 HTTP/1.1。imageClient / apiClient 由 client 派生，自动继承。
     */
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder =
        addInterceptor(ZodThreadApiInterceptor(baseUrl, ::authCookie))
            .addInterceptor { chain ->
                val request = chain.request()
                if (!request.url.host.equals("zodgame.xyz", ignoreCase = true)) {
                    return@addInterceptor chain.proceed(request)
                }
                val cookie = webViewCookies(request.url.toString())
                val newRequest = if (cookie.isBlank()) {
                    request.newBuilder().removeHeader("Cookie").build()
                } else {
                    request.newBuilder().header("Cookie", cookie).build()
                }
                chain.proceed(newRequest)
            }
            .rateLimit(permits = 6, period = 1.seconds, interval = 150.milliseconds) {
                it.host == "zodgame.xyz" &&
                    it.encodedPath == "/api/mobile/index.php" &&
                    it.queryParameter("module") != "viewthread"
            }
            .dns(ZodDns)
            .protocols(listOf(Protocol.HTTP_1_1))

    /**
     * OkHttp 自带的 CookieJar 会重新拼 Cookie 头，可能和 WebView 实际发送的不完全一致。
     * 这里改为直接把 CookieManager 里的整段 Cookie 放进请求头，响应里的 Set-Cookie 仍写回 WebView。
     */
    private val webViewCookieJar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
            for (cookie in cookies) {
                runCatching { manager.setCookie(url.toString(), cookie.toString()) }
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> = emptyList()
    }

    private val apiClient: OkHttpClient by lazy {
        client.newBuilder()
            .cookieJar(webViewCookieJar)
            .addInterceptor(
                ZodWebViewFallbackInterceptor(
                    baseHost = "zodgame.xyz",
                    hasLogin = ::hasLoginCookie,
                    fetchBlocking = ::fetchViaWebViewBlocking,
                ),
            )
            .build()
    }

    /**
     * OkHttp 的 TLS 指纹和 WebView 不同，站点有时只给 OkHttp 返回 Cloudflare JS 挑战页。
     * 兜底时改由隐藏 WebView 在 zodgame.xyz 同源页面里 fetch，Cookie 与登录态共用。
     */
    private val webViewFetcher by lazy {
        ZodWebViewFetcher(baseUrl, webViewUserAgent, ::looksLikeChallenge)
    }

    /**
     * 列表封面先返回本机 URL，由 Coil 按需加载；
     * 代理读取帖子 JSON，取首帖第一张图并回传，避免信息流等 50 个详情页。
     */
    private val imageServer by lazy {
        ImageServerManager(
            client = imageClient,
            userAgent = webViewUserAgent,
            referer = "$baseUrl/",
            preferredPort = COVER_PORT,
            maxCacheEntries = 16,
            transform = ::coverBytes,
            validateRemote = {
                it.startsWith("$baseUrl/api/mobile/index.php?version=4&module=viewthread&tid=")
            },
        )
    }

    init {
        runCatching { imageServer.ensureStarted() }
    }

    private val searchHeaders: Headers by lazy {
        headers.newBuilder()
            .set("Referer", "$baseUrl/search.php?mod=forum&mobile=no")
            .build()
    }

    private val signHeaders: Headers by lazy {
        headers.newBuilder()
            .set("Referer", "$baseUrl/plugin.php?id=dsu_paulsign:sign&mobile=no")
            .build()
    }

    private val boardIcons = ConcurrentHashMap<Int, String>()
    private val desktopThreadCache = ConcurrentHashMap<String, Pair<Long, ApiVariables>>()
    private val searchSessions = ConcurrentHashMap<String, SearchSession>()

    private val searchMutex = Mutex()
    private var lastSearchAt = 0L

    /** 热门和最近更新共用一份周榜/最新帖，避免两个 tab 各抓一次。 */
    private val feedMutex = Mutex()
    private var feedPool: List<FeedEntry>? = null
    private var feedLoadedAt = 0L

    // ============================== 列表 ==============================

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", webViewUserAgent)
        .set("Referer", "$baseUrl/")
        .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .set("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header(
            "热门/最近更新 = 各资源版块近一周新帖（高流量版块最多取最新 3 页，按回复数 / 最后回复排序）；" +
                "搜索页可选版块、排序和时间。部分资源区需要 Lv.2，搜索最多返回站点提供的 100 条结果。",
        ),
        BoardFilter(),
        SortFilter(),
        TimeFilter(),
    )

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addEditTextPreference(
            key = PREF_LOGIN_USER,
            default = "",
            title = "ZodGame 账号",
            summary = "可选；填好后点下面的「账号密码登录」输入验证码",
            inputType = InputType.TYPE_CLASS_TEXT,
        )
        screen.addEditTextPreference(
            key = PREF_LOGIN_PASS,
            default = "",
            title = "ZodGame 密码",
            summary = "只保存在本机插件设置里；登录成功后会把 Cookie 写进 WebView",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        )
        screen.addPreference(
            Preference(screen.context).apply {
                title = "账号密码登录"
                summary = "读取站点验证码图片，输入后登录；登录成功会同步给 WebView"
                setOnPreferenceClickListener {
                    startPasswordLogin(screen.context)
                    true
                }
            },
        )
        val loginStatus = Preference(screen.context).apply {
            title = "账号密码登录状态"
            summary = loginStatusPref.ifBlank { "还没有用账号密码登录过" }
            setOnPreferenceClickListener {
                val detail = loginDetailPref.ifBlank {
                    loginStatusPref.ifBlank { "还没有登录记录" }
                }
                AlertDialog.Builder(screen.context)
                    .setTitle("账号密码登录状态")
                    .setMessage(detail)
                    .setPositiveButton("关闭", null)
                    .show()
                true
            }
        }
        loginStatusPreference = loginStatus
        screen.addPreference(loginStatus)

        screen.addSwitchPreference(
            key = PREF_AUTO_SIGN,
            default = true,
            title = "自动签到",
            summary = "每天第一次刷列表时自动签到（使用 Aniyomi WebView 里的登录状态）",
        )
        screen.addPreference(
            Preference(screen.context).apply {
                title = "立即签到"
                summary = "手动签到一次，结果会弹提示"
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
                val detail = signDetailPref.ifBlank {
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

    // ============================== 账号密码登录 ==============================

    private data class LoginPage(
        val formhash: String,
        val loginhash: String,
        val seccodehash: String,
        val referer: String,
        val codemodid: String,
    )

    private fun loginPageUrl(): String = "$baseUrl/member.php?mod=logging&action=login&mobile=no"

    private fun startPasswordLogin(context: Context) {
        val user = loginUserPref.trim()
        val pass = loginPassPref
        if (user.isEmpty() || pass.isEmpty()) {
            toast("请先在插件设置里填写 ZodGame 账号和密码")
            return
        }
        if (!loginRunning.compareAndSet(false, true)) {
            toast("正在登录，请稍等…")
            return
        }
        toast("正在获取登录验证码…")
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val page = fetchLoginPage()
                if (page.seccodehash.isBlank()) {
                    withContext(Dispatchers.Main) {
                        submitPasswordLogin(page, "", user, pass)
                    }
                } else {
                    val bitmap = fetchCaptcha(page)
                    withContext(Dispatchers.Main) {
                        showCaptchaDialog(context, page, bitmap, user, pass)
                    }
                }
            } catch (e: CancellationException) {
                loginRunning.set(false)
                throw e
            } catch (e: Throwable) {
                loginRunning.set(false)
                val message = e.message ?: "获取登录页失败"
                recordLoginStatus("登录失败", message)
                toast(message)
            }
        }
    }

    private fun fetchLoginPage(): LoginPage {
        val request = Request.Builder()
            .url(loginPageUrl())
            .headers(headers.newBuilder().set("Referer", "$baseUrl/").build())
            .cacheControl(CacheControl.FORCE_NETWORK)
            .build()
        val body = apiClient.newCall(request).execute().use { response ->
            val text = response.body.string()
            if (!response.isSuccessful) {
                if (response.header("cf-mitigated")?.contains("challenge", ignoreCase = true) == true ||
                    looksLikeChallenge(text)
                ) {
                    throw Exception(CLOUDFLARE_MESSAGE)
                }
                if (response.code == 429) throw Exception(RATE_LIMIT_MESSAGE)
                throw Exception("ZodGame：获取登录页失败（HTTP ${response.code}）")
            }
            if (looksLikeChallenge(text)) throw Exception(CLOUDFLARE_MESSAGE)
            text
        }
        val document = Jsoup.parse(body, baseUrl)
        val form = document.select("form").firstOrNull { candidate ->
            candidate.selectFirst("input[name=username]") != null &&
                candidate.selectFirst("input[name=password]") != null
        } ?: run {
            if (document.selectFirst("a[href*='action=logout']") != null) {
                throw Exception("ZodGame：当前已经是登录状态，无需重复登录；要换号请先在 WebView 退出。")
            }
            throw Exception("ZodGame：登录页里没找到账号密码表单（站点可能改版）")
        }
        val formhash = form.selectFirst("input[name=formhash]")?.attr("value")?.trim().orEmpty()
        val action = form.attr("action").trim()
        val loginhash = Regex("loginhash=([A-Za-z0-9]+)").find(action)?.groupValues?.get(1)
            ?: Regex("loginform_([A-Za-z0-9]+)").find(form.id())?.groupValues?.get(1)
            ?: ""
        val seccodehash = form.selectFirst("input[name=seccodehash]")?.attr("value")?.trim().orEmpty()
            .ifEmpty { detectIdhash(body) }
        val referer = form.selectFirst("input[name=referer]")?.attr("value")?.trim().orEmpty()
            .ifBlank { "$baseUrl/" }
        val codemodid = form.selectFirst("input[name=seccodemodid]")?.attr("value")?.trim().orEmpty()
            .ifBlank { "member::logging" }
        if (formhash.isEmpty() || loginhash.isEmpty()) {
            throw Exception("ZodGame：登录页解析失败（formhash/loginhash 缺失）")
        }
        return LoginPage(formhash, loginhash, seccodehash, referer, codemodid)
    }

    private fun detectIdhash(html: String): String {
        val patterns = listOf(
            """updateseccode\(\s*['"]([A-Za-z0-9]+)['"]""",
            """id=["']seccode_([A-Za-z0-9]+)["']""",
            """id=["']seccodeverify_([A-Za-z0-9]+)["']""",
            """misc\.php\?mod=seccode(?:&amp;|&)update=[^&"']+(?:&amp;|&)idhash=([A-Za-z0-9]+)""",
        )
        for (pattern in patterns) {
            Regex(pattern).find(html)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return ""
    }

    private fun fetchCaptcha(page: LoginPage): Bitmap {
        val loginUrl = loginPageUrl()
        runCatching {
            val url = "$baseUrl/misc.php?mod=seccode&action=update&idhash=${page.seccodehash}&inajax=1"
            apiClient.newCall(
                Request.Builder()
                    .url(url)
                    .headers(
                        headers.newBuilder()
                            .set("Referer", loginUrl)
                            .set("X-Requested-With", "XMLHttpRequest")
                            .build(),
                    )
                    .build(),
            ).execute().use { it.body?.string() }
        }
        val url = "$baseUrl/misc.php?mod=seccode&update=${System.currentTimeMillis()}" +
            "&idhash=${page.seccodehash}"
        val request = Request.Builder()
            .url(url)
            .headers(headers.newBuilder().set("Referer", loginUrl).build())
            .cacheControl(CacheControl.FORCE_NETWORK)
            .build()
        apiClient.newCall(request).execute().use { response ->
            val bytes = response.body.bytes()
            if (!response.isSuccessful) {
                val text = bytes.toString(Charsets.UTF_8)
                if (response.header("cf-mitigated")?.contains("challenge", ignoreCase = true) == true ||
                    looksLikeChallenge(text)
                ) {
                    throw Exception(CLOUDFLARE_MESSAGE)
                }
                throw Exception("ZodGame：获取登录验证码失败（HTTP ${response.code}）")
            }
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: throw Exception("ZodGame：登录验证码不是图片（可能被站点拦截）")
            return bitmap
        }
    }

    private fun showCaptchaDialog(
        context: Context,
        page: LoginPage,
        bitmap: Bitmap,
        user: String,
        pass: String,
    ) {
        val density = context.resources.displayMetrics.density
        val padding = (16 * density).toInt()
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, 0)
        }
        layout.addView(
            TextView(context).apply {
                text = "账号：$user\n请输入图片里的验证码（看不清就取消后再点一次）"
                textSize = 14f
            },
        )
        layout.addView(
            ImageView(context).apply {
                setImageBitmap(bitmap)
                adjustViewBounds = true
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (64 * density).toInt(),
                ).apply { topMargin = (8 * density).toInt() }
            },
        )
        val input = EditText(context).apply {
            hint = "验证码"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = (8 * density).toInt() }
        }
        layout.addView(input)

        var submitting = false
        val dialog = AlertDialog.Builder(context)
            .setTitle("ZodGame 账号密码登录")
            .setView(layout)
            .setPositiveButton("登录", null)
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val code = input.text.toString().trim()
                if (code.isEmpty()) {
                    input.error = "请输入验证码"
                    return@setOnClickListener
                }
                submitting = true
                dialog.dismiss()
                submitPasswordLogin(page, code, user, pass)
            }
        }
        dialog.setOnDismissListener {
            if (!submitting) loginRunning.set(false)
        }
        dialog.show()
        input.requestFocus()
    }

    private fun submitPasswordLogin(page: LoginPage, code: String, user: String, pass: String) {
        recordLoginStatus("正在登录…", "正在用账号 $user 登录")
        toast("ZodGame：正在登录…")
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val username = postLogin(page, code, user, pass)
                val message = if (username.isBlank()) "登录成功" else "登录成功：$username"
                recordLoginStatus("登录成功", "$message；登录 Cookie 已写入 WebView。")
                toast("ZodGame：$message")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val message = e.message ?: "登录失败"
                recordLoginStatus("登录失败", message)
                toast(message)
            } finally {
                loginRunning.set(false)
            }
        }
    }

    private fun postLogin(page: LoginPage, code: String, user: String, pass: String): String {
        val loginUrl = loginPageUrl()
        val url = "$baseUrl/member.php?mod=logging&action=login&loginsubmit=yes&loginhash=${page.loginhash}"
        val form = FormBody.Builder()
            .add("formhash", page.formhash)
            .add("referer", page.referer)
            .add("loginfield", "username")
            .add("username", user)
            .add("password", pass)
            .add("questionid", "0")
            .add("answer", "")
            .add("cookietime", "2592000")
            .apply {
                if (page.seccodehash.isNotBlank() && code.isNotBlank()) {
                    add("seccodehash", page.seccodehash)
                    add("seccodemodid", page.codemodid)
                    add("seccodeverify", code)
                }
            }
            .build()
        val request = Request.Builder()
            .url(url)
            .headers(
                headers.newBuilder()
                    .set("Referer", loginUrl)
                    .set("Origin", baseUrl)
                    .build(),
            )
            .post(form)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .build()
        val body = apiClient.newCall(request).execute().use { response ->
            val text = response.body.string()
            if (!response.isSuccessful) {
                if (response.header("cf-mitigated")?.contains("challenge", ignoreCase = true) == true ||
                    looksLikeChallenge(text)
                ) {
                    throw Exception(CLOUDFLARE_MESSAGE)
                }
                if (response.code == 429) throw Exception(RATE_LIMIT_MESSAGE)
                throw Exception("ZodGame：登录请求失败（HTTP ${response.code}）")
            }
            if (looksLikeChallenge(text)) throw Exception(CLOUDFLARE_MESSAGE)
            text
        }
        loginErrorMessage(body)?.let { throw Exception("ZodGame：$it") }
        waitForLoginUsername()?.let {
            runCatching { CookieManager.getInstance().flush() }
            return it
        }
        throw Exception("ZodGame：登录失败（未检测到登录 Cookie，请检查账号密码。）")
    }

    private fun waitForLoginUsername(): String? {
        repeat(4) {
            if (hasLoginCookie()) {
                fetchMemberUsername()?.let { return it }
            }
            try {
                Thread.sleep(250)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        return null
    }

    private fun fetchMemberUsername(): String? {
        val request = Request.Builder()
            .url("$baseUrl/api/mobile/index.php?version=4&module=login")
            .headers(headers)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .build()
        return runCatching {
            apiClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val text = response.body.string()
                if (!text.trimStart().startsWith("{")) return@use null
                val variables = JSONObject(text).optJSONObject("Variables") ?: return@use null
                val uid = variables.optString("member_uid")
                if (uid.isEmpty() || uid == "0") return@use null
                variables.optString("member_username").ifBlank { "已登录" }
            }
        }.getOrNull()
    }

    private fun loginErrorMessage(body: String): String? {
        val cdata = Regex("<!\\[CDATA\\[(.*?)]]>", RegexOption.DOT_MATCHES_ALL)
            .find(body)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val document = runCatching { Jsoup.parse(body, baseUrl) }.getOrNull()
        val direct = document?.selectFirst(".alert_error, .alert_info, #messagetext, .alert_right")
            ?.text()?.trim().orEmpty()
        val text = when {
            direct.isNotBlank() -> direct
            cdata.isNotBlank() -> Jsoup.parse(cdata).text().trim()
            else -> ""
        }
        val message = text.take(160)
        if (message.isBlank()) return null
        if (message.contains("密码错误次数过多") || message.contains("次数过多") || message.contains("15 分钟")) {
            return "密码错误次数过多，请 15 分钟后再试。"
        }
        if (message.contains("验证码") &&
            (message.contains("错误") || message.contains("不正确") || message.contains("填写"))
        ) {
            return "验证码错误，请重新点「账号密码登录」再试。"
        }
        val markers = listOf(
            "登录失败", "密码错误", "账号不存在", "用户不存在", "您还可以尝试",
            "等待验证", "未激活", "禁止登录", "访问被拒绝",
        )
        return if (markers.any { message.contains(it) }) message else null
    }

    private fun recordLoginStatus(short: String, message: String) {
        val detail = buildString {
            append("时间：").append(nowText()).append('\n')
            append("结果：").append(short)
            if (message.isNotBlank()) append('\n').append(message)
        }
        loginStatusPref = short
        loginDetailPref = detail
        Handler(Looper.getMainLooper()).post {
            loginStatusPreference?.summary = short
        }
    }

    private fun loginMessage(): String =
        if (loginUserPref.isNotBlank() && loginPassPref.isNotBlank()) {
            "ZodGame：还没有登录。请到插件设置里点「账号密码登录」，输入验证码完成登录。"
        } else {
            LOGIN_MESSAGE
        }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        if (page <= 1) maybeDailySign()
        return resourceFeedPage(page, "replies")
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        if (page <= 1) maybeDailySign()
        return resourceFeedPage(page, "lastpost")
    }

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        if (page <= 1) maybeDailySign()
        val board = boardOf(filters)
        val sort = sortOf(filters)
        val time = timeOf(filters)
        val keyword = query.trim()

        if (keyword.isEmpty() && time == "0") {
            return if (board == 0) {
                resourceFeedPage(page, sort)
            } else {
                boardPage(board, sort, page)
            }
        }

        return searchPage(page, keyword, board, sort, time)
    }

    /**
     * 热门/最近更新：逐个子版块按发帖时间读取，保留一周内新发布的帖子，
     * 再在本地按回复数或最后回复时间排序。按「最后回复」翻版块会把被顶起来的老帖算进来，
     * 所以只看发帖时间；置顶公告（displayorder 非 0）不参与榜单。
     */
    private suspend fun resourceFeedPage(page: Int, sort: String): AnimesPage = feedMutex.withLock {
        val now = System.currentTimeMillis()
        if (feedPool == null || (page <= 1 && now - feedLoadedAt > FEED_CACHE_TTL_MS)) {
            feedPool = loadFeed()
            feedLoadedAt = now
        }

        val all = feedPool.orEmpty().sortedWith(feedComparator(sort))
        val end = page * PAGE_SIZE
        val start = (page - 1) * PAGE_SIZE
        if (start >= all.size) {
            AnimesPage(emptyList(), false)
        } else {
            val items = all.subList(start, minOf(end, all.size)).map { it.toAnime() }
            AnimesPage(items, all.size > end)
        }
    }

    private suspend fun loadFeed(): List<FeedEntry> {
        val cutoff = System.currentTimeMillis() / 1000 - FEED_WINDOW_SECONDS
        val semaphore = Semaphore(FEED_CONCURRENCY)
        val entries = coroutineScope {
            FEED_BOARDS.map { board ->
                async { semaphore.withPermit { collectBoardFeed(board, cutoff) } }
            }.awaitAll().flatten()
        }

        val unique = LinkedHashMap<String, FeedEntry>()
        for (entry in entries) unique.putIfAbsent(entry.tid, entry)
        return unique.values.toList()
    }

    private suspend fun collectBoardFeed(board: FeedBoard, cutoff: Long): List<FeedEntry> {
        val result = ArrayList<FeedEntry>()
        var page = 1
        while (page <= board.maxPages) {
            val variables = try {
                getApi(boardApiUrl(board.id, "dateline", page, board.tpp))
            } catch (_: BoardUnavailableException) {
                break
            }
            val threads = variables.forum_threadlist
            val normal = threads.filter { (it.displayorder ?: "0") == "0" }
            if (normal.isEmpty()) break

            val icon = iconUrl(variables.forum?.icon)
            for (thread in normal) {
                val entry = toFeedEntry(board, thread, cutoff, icon) ?: continue
                result.add(entry)
            }

            val oldest = normal.mapNotNull { it.dbdateline?.toLongOrNull() }.minOrNull() ?: break
            val total = variables.forum?.threads?.toLongOrNull() ?: 0L
            val noMorePages = if (total > 0L) {
                page.toLong() * board.tpp >= total
            } else {
                normal.size < board.tpp
            }
            if (oldest < cutoff || noMorePages) break
            page++
        }
        return result
    }

    private fun toFeedEntry(
        board: FeedBoard,
        thread: ApiThread,
        cutoff: Long,
        icon: String?,
    ): FeedEntry? {
        val tid = thread.tid.takeIf { it.isNotBlank() } ?: return null
        if ((thread.displayorder ?: "0") != "0") return null
        val postDate = thread.dbdateline?.toLongOrNull() ?: return null
        if (postDate < cutoff) return null
        val lastPost = thread.dblastpost?.toLongOrNull() ?: postDate

        return FeedEntry(
            tid = tid,
            title = thread.subject?.trim().orEmpty().ifBlank { "ZodGame #$tid" },
            author = thread.author?.trim()?.takeIf { it.isNotEmpty() },
            boardName = board.name,
            replies = thread.replies?.toIntOrNull() ?: 0,
            views = thread.views?.toIntOrNull() ?: 0,
            postDate = postDate,
            lastPost = lastPost,
            icon = icon,
        )
    }

    private fun feedComparator(sort: String): Comparator<FeedEntry> = when (sort) {
        "replies" -> compareByDescending<FeedEntry> { it.replies }
            .thenByDescending { it.lastPost }
            .thenByDescending { it.postDate }
            .thenBy { it.tid }
        "dateline" -> compareByDescending<FeedEntry> { it.postDate }
            .thenByDescending { it.lastPost }
            .thenByDescending { it.replies }
            .thenBy { it.tid }
        "views" -> compareByDescending<FeedEntry> { it.views }
            .thenByDescending { it.lastPost }
            .thenByDescending { it.replies }
            .thenBy { it.tid }
        else -> compareByDescending<FeedEntry> { it.lastPost }
            .thenByDescending { it.replies }
            .thenByDescending { it.postDate }
            .thenBy { it.tid }
    }

    /** 直接浏览版块：不做本地排序，完全按站点顺序和分页。 */
    private suspend fun boardPage(boardId: Int, sort: String, page: Int): AnimesPage {
        val variables = getApi(boardApiUrl(boardId, sort, page, BOARD_PAGE_SIZE))
        val forum = variables.forum
        val boardName = forum?.name?.trim()?.takeIf { it.isNotEmpty() }
            ?: BOARD_NAMES_BY_ID[boardId]
            ?: "ZodGame"
        val icon = iconUrl(forum?.icon)
        val items = variables.forum_threadlist
            .filter { (it.displayorder ?: "0") == "0" }
            .mapNotNull { thread ->
                thread.toListAnime(boardId, boardName, icon)
            }
        val total = forum?.threads?.toIntOrNull() ?: 0
        val hasNext = items.isNotEmpty() &&
            (if (total > 0) page * BOARD_PAGE_SIZE < total else items.size >= BOARD_PAGE_SIZE)
        return AnimesPage(items, hasNext)
    }

    private fun ApiThread.toListAnime(boardId: Int, boardName: String, icon: String?): SAnime? {
        val tid = tid.takeIf { it.isNotBlank() } ?: return null
        return SAnime.create().apply {
            url = threadPath(tid)
            title = cleanTitle(subject).ifBlank { "ZodGame #$tid" }
            author = this@toListAnime.author?.trim()?.takeIf { it.isNotEmpty() }
            genre = boardName
            description = "ZodGame · $boardName"
            thumbnail_url = coverUrl(tid) ?: icon
            status = SAnime.COMPLETED
            update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
            initialized = false
        }
    }

    // ============================== 搜索 ==============================

    private suspend fun searchPage(
        page: Int,
        keyword: String,
        board: Int,
        sort: String,
        time: String,
    ): AnimesPage {
        val key = "$keyword\u0000$board\u0000$sort\u0000$time"
        if (page <= 1) {
            val document = submitSearch(searchUrl(keyword, board, sort, time))
            val pagination = parseSearchPagination(document)
            val session = SearchSession(pagination.pageTemplate, pagination.maxPage)
            rememberSearchSession(key, session)
            return AnimesPage(parseSearchRows(document), 1 < session.maxPage)
        }

        val session = searchSessions[key]
            ?: throw Exception("ZodGame：搜索会话已过期，请返回第一页重新搜索。")
        if (page > session.maxPage) return AnimesPage(emptyList(), false)
        val template = session.pageTemplate ?: return AnimesPage(emptyList(), false)
        val document = getHtml(desktopSearchPageUrl(template, page), searchHeaders)
        return AnimesPage(parseSearchRows(document), page < session.maxPage)
    }

    /** 搜索结果的翻页链接不带 mobile=no，而本站会按 UA 返回完全不同的手机版页面。 */
    private fun desktopSearchPageUrl(template: String, page: Int): String =
        template.replaceFirst("%d", page.toString()) + "&mobile=no"

    private suspend fun submitSearch(url: String): Document {
        searchMutex.withLock {
            val now = System.currentTimeMillis()
            val wait = SEARCH_INTERVAL_MS - (now - lastSearchAt)
            if (wait > 0) {
                throw Exception(
                    "ZodGame：搜索太频繁，站点限制每 30 秒只能搜索一次，请约 " +
                        "${(wait + 999) / 1000} 秒后再试。",
                )
            }
            lastSearchAt = now
        }

        return try {
            getHtml(url, searchHeaders)
        } catch (e: Exception) {
            // 登录/Cookie/网络错误时站点通常还没有记一次搜索，清掉本地计时，避免登录回来立刻被拦。
            if (e.message?.contains("30 秒") != true) {
                lastSearchAt = 0L
            }
            throw e
        }
    }

    private suspend fun getHtml(url: String, requestHeaders: Headers = headers): Document {
        val response = apiClient.get(
            url,
            requestHeaders,
            cacheControl = CacheControl.FORCE_NETWORK,
            ensureSuccess = false,
        )
        return response.use {
            val body = it.body.string()
            val document = Jsoup.parse(body, baseUrl)
            val challenged = it.header("cf-mitigated")?.contains("challenge", ignoreCase = true) == true ||
                looksLikeChallenge(body)
            if (hasLoginCookie() && (challenged || !it.isSuccessful || isChallengePage(document))) {
                val fallback = fetchHtmlViaWebView(
                    url,
                    timeoutMs = 20_000L,
                    ready = { body ->
                        body.contains("action=logout") || body.contains("pbw") || body.contains("thread_subject")
                    },
                )?.let { body ->
                    Jsoup.parse(body, baseUrl).takeIf { parsed -> !isChallengePage(parsed) }
                }
                if (fallback != null) {
                    checkPage(fallback)
                    return@use fallback
                }
            }
            if (!it.isSuccessful) {
                if (challenged || isChallengePage(document)) throw Exception(cloudflareMessage(it.code))
                throw Exception("ZodGame：HTTP ${it.code}")
            }
            if (challenged) throw Exception(cloudflareMessage(it.code))
            checkPage(document)
            document
        }
    }

    private fun checkPage(document: Document) {
        if (isChallengePage(document)) throw Exception(CLOUDFLARE_MESSAGE)

        // 登录后的桌面页面一定有退出链接；搜索页不会出现中文「欢迎您」这种依赖用户名的文案。
        if (document.selectFirst("a[href*='action=logout']") == null) {
            throw Exception(loginMessage())
        }

        // 只检查提示区，避免帖子标题里恰好含有「没有权限」之类的词导致正常搜索被误判。
        val notice = if (document.title().contains("提示信息")) {
            document.text()
        } else {
            document.select(".alert_error, .alert_info, #messagelogin, .tip").text()
        }
        if (notice.contains("30 秒内只能进行一次搜索")) {
            throw Exception("ZodGame：搜索太频繁，站点限制每 30 秒只能搜索一次，请稍后再试。")
        }
        if (notice.contains("您没有权限") || notice.contains("没有权限") ||
            notice.contains("只有注册会员") || notice.contains("积分不足")
        ) {
            throw Exception(NO_ACCESS_MESSAGE)
        }
        if (notice.contains("尚未登录") || notice.contains("请登录")) {
            throw Exception(loginMessage())
        }
    }

    private fun parseSearchPagination(document: Document): SearchPagination {
        var maxPage = 0
        var template: String? = null
        for (link in document.select(".pg a[href*='page=']")) {
            val href = link.absUrl("href").ifBlank { link.attr("href") }
            val match = SEARCH_PAGE_QUERY_REGEX.find(href) ?: continue
            val page = match.groupValues[2].toIntOrNull() ?: continue
            if (page > maxPage) maxPage = page
            if (template == null) {
                template = href.replaceRange(match.groups[2]!!.range, "%d")
            }
        }
        return SearchPagination(maxOf(1, maxPage), template)
    }

    private fun rememberSearchSession(key: String, session: SearchSession) {
        if (searchSessions.size >= MAX_SEARCH_SESSIONS && !searchSessions.containsKey(key)) {
            searchSessions.keys.firstOrNull()?.let(searchSessions::remove)
        }
        searchSessions[key] = session
    }

    private fun parseSearchRows(document: Document): List<SAnime> {
        val result = ArrayList<SAnime>()
        val seen = HashSet<String>()
        for (item in document.select("li.pbw")) {
            val link = item.selectFirst("h3 a[href*='tid=']") ?: continue
            val href = link.absUrl("href").ifBlank { link.attr("href") }
            val tid = TID_REGEX.find(href)?.groupValues?.get(1) ?: continue
            if (!seen.add(tid)) continue

            val meta = item.select("p").lastOrNull()?.select("span").orEmpty()
            val boardLink = meta.getOrNull(2)?.selectFirst("a[href*='fid=']")
            val boardId = boardLink?.attr("href")?.let {
                FID_REGEX.find(it)?.groupValues?.get(1)?.toIntOrNull()
            }
            val boardName = boardLink?.text()?.trim()?.takeIf { it.isNotEmpty() }
            val author = meta.getOrNull(1)?.selectFirst("a")?.text()?.trim()?.takeIf { it.isNotEmpty() }

            result.add(
                SAnime.create().apply {
                    url = threadPath(tid)
                    title = link.text().trim().ifBlank { "ZodGame #$tid" }
                    this.author = author
                    genre = boardName
                    description = boardName?.let { "ZodGame · $it" }
                    thumbnail_url = coverUrl(tid) ?: boardId?.let { boardIcons[it] }
                    status = SAnime.COMPLETED
                    update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
                    initialized = false
                },
            )
        }
        return result
    }

    private fun searchUrl(keyword: String, board: Int, sort: String, time: String): String =
        baseUrl.toHttpUrl().newBuilder()
            .addPathSegments("search.php")
            .addQueryParameter("mod", "forum")
            .addQueryParameter("mobile", "no")
            .addQueryParameter("searchsubmit", "yes")
            .addQueryParameter("srchtxt", keyword)
            .addQueryParameter("srchfrom", time)
            .addQueryParameter("before", "0")
            .addQueryParameter("orderby", sort)
            .addQueryParameter("ascdesc", "desc")
            .addQueryParameter("srchfid[]", if (board == 0) "all" else board.toString())
            .build()
            .toString()

    // ============================== 签到 ==============================

    private suspend fun maybeDailySign() {
        if (!autoSignPref) return
        if (!hasLoginCookie()) return
        if (lastSignPref >= todayKey()) return
        if (!signRunning.compareAndSet(false, true)) return

        try {
            val result = try {
                withContext(Dispatchers.IO) { performSign() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SignResult(false, e.message ?: "网络异常")
            }
            handleSignResult(result, manual = false)
        } finally {
            signRunning.set(false)
        }
    }

    private fun signNow() {
        if (!signRunning.compareAndSet(false, true)) {
            toast("正在签到…")
            return
        }
        toast("正在签到…")
        Thread {
            try {
                val result = try {
                    performSign()
                } catch (e: Exception) {
                    SignResult(false, e.message ?: "网络异常")
                }
                handleSignResult(result, manual = true)
            } finally {
                signRunning.set(false)
            }
        }.start()
    }

    private fun handleSignResult(result: SignResult, manual: Boolean) {
        val short = (if (result.success) "成功：" else "失败：") + result.message
        val detail = buildString {
            append("时间：").append(nowText()).append('\n')
            append("结果：").append(short)
            if (result.detail.isNotBlank()) append('\n').append(result.detail)
        }
        recordSignStatus(short, detail)

        if (result.success) {
            lastSignPref = todayKey()
            toast("签到：${result.message}")
        } else if (manual) {
            toast("签到失败：${result.message}")
        }
    }

    private fun performSign(): SignResult {
        return synchronized(signLock) {
            val page = try {
            fetchSignPage()
        } catch (e: Exception) {
            return SignResult(false, e.message ?: "签到页请求失败")
        }

        val form = page.selectFirst("form#qiandao")
        if (form == null) {
            val text = page.text()
            if (text.contains("今天已经签到") || text.contains("已经签到过了")) {
                return SignResult(true, "今日已签到", "签到页显示今天已签到")
            }
            return SignResult(false, "找不到签到表单（可能未登录或站点改版）")
        }

        val formhash = form.selectFirst("input[name=formhash]")?.attr("value")?.trim().orEmpty()
        if (formhash.isEmpty()) return SignResult(false, "签到表单缺少 formhash")
        val action = form.absUrl("action").ifBlank { form.attr("action") }
        if (action.isBlank()) return SignResult(false, "找不到签到提交地址")

        val body = FormBody.Builder()
            .add("formhash", formhash)
            .add("qdxq", "kx")
            .build()
        val actionUrl = withMobileNo(action)
        val request = Request.Builder()
            .url(actionUrl)
            .headers(signHeaders)
            .post(body)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .build()
        val postBody = try {
            apiClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw Exception("ZodGame：签到请求 HTTP ${response.code}")
                }
                response.body.string()
            }
        } catch (e: Exception) {
            return SignResult(false, e.message ?: "签到请求失败")
        }

        val postDocument = Jsoup.parse(postBody, baseUrl)
        val message = postDocument.selectFirst(".c")?.text()?.trim().orEmpty()
        val postText = postDocument.text()
        if (message.contains("签到成功") || message.contains("已经签到") ||
            postText.contains("恭喜你签到成功")
        ) {
            return SignResult(
                true,
                message.ifEmpty { "签到成功" },
                "签到接口返回：${message.ifEmpty { "签到成功" }}",
            )
        }

        // 极少数情况下接口提示被主题改版，直接回签到页确认一次。
        val after = runCatching { fetchSignPage() }.getOrNull()
        if (after != null) {
            val afterForm = after.selectFirst("form#qiandao")
            val afterText = after.text()
            if (afterForm == null &&
                (afterText.contains("今天已经签到") || afterText.contains("已经签到过了"))
            ) {
                return SignResult(true, "今日已签到", "签到页显示今天已签到")
            }
        }
            SignResult(false, message.ifBlank { "签到接口没有返回成功提示" })
        }
    }

    private fun fetchSignPage(): Document {
        val pageUrl = "$baseUrl/$SIGN_PAGE_PATH"
        val request = Request.Builder()
            .url(pageUrl)
            .headers(signHeaders)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .build()
        apiClient.newCall(request).execute().use { response ->
            val body = response.body.string()
            val document = Jsoup.parse(body, baseUrl)
            val challenged = response.header("cf-mitigated")?.contains("challenge", ignoreCase = true) == true ||
                looksLikeChallenge(body)
            if (!response.isSuccessful) {
                if (challenged || isChallengePage(document)) throw Exception(cloudflareMessage(response.code))
                throw Exception("ZodGame：签到页 HTTP ${response.code}")
            }
            if (challenged) throw Exception(cloudflareMessage(response.code))
            checkPage(document)
            return document
        }
    }

    private fun withMobileNo(url: String): String = when {
        url.contains("mobile=", ignoreCase = true) -> url
        url.contains("?") -> "$url&mobile=no"
        else -> "$url?mobile=no"
    }

    private fun authCookie(): String {
        val raw = runCatching { CookieManager.getInstance().getCookie("$baseUrl/") }
            .getOrNull()
            .orEmpty()
        if (raw.isBlank()) return ""
        for (cookie in raw.split(';')) {
            val name = cookie.substringBefore('=').trim()
            if (name.endsWith("_auth")) return cookie.substringAfter('=', "").trim()
        }
        return ""
    }

    private fun hasLoginCookie(): Boolean = authCookie().isNotBlank()

    private fun webViewCookies(url: String): String =
        runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull().orEmpty()

    private fun todayKey(): Long {
        val format = SimpleDateFormat("yyyyMMdd", Locale.US)
        format.timeZone = TimeZone.getTimeZone("Asia/Shanghai")
        return format.format(Date()).toLong()
    }

    private fun nowText(): String {
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        format.timeZone = TimeZone.getTimeZone("Asia/Shanghai")
        return format.format(Date())
    }

    private fun recordSignStatus(short: String, detail: String) {
        signStatusPref = short
        signDetailPref = detail
        Handler(Looper.getMainLooper()).post {
            signStatusPreference?.summary = short
        }
    }

    private fun toast(message: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
        }
    }

    // ============================== 详情 / 剧集 ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val id = tidOf(anime.url)
        // 先用结构化 API（比整张电脑版网页小很多）；失败时再解析电脑版页面。
        val variables = try {
            getApi(threadApiUrl(id))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            getDesktopThread(id) ?: throw e
        }
        val thread = variables.thread
            ?: throw Exception("ZodGame：帖子不存在，或当前账号无权查看。")
        val firstPost = variables.postlist.firstOrNull { it.first == "1" }
            ?: variables.postlist.firstOrNull()
        val attachments = attachmentsOf(firstPost?.attachments)
        // v1 接口不会把 [attach] / [attachimg] 替换成图片，图片本身由下面的附件列表补上。
        val content = Jsoup.parse(firstPost?.message.orEmpty().replace(ATTACH_TAG_REGEX, ""), baseUrl)
        val images = imageUrls(content)
        val readaccess = variables.readaccess?.toLongOrNull() ?: 0L

        val newAnime = if (fetchDetails) {
            buildThreadAnime(anime, id, thread, firstPost, content, attachments, images, readaccess)
        } else {
            anime
        }
        val newEpisodes = if (fetchEpisodes) {
            parseThreadEpisodes(content, attachments, images, readaccess)
        } else {
            episodes
        }
        return SAnimeUpdate(newAnime, newEpisodes)
    }

    /**
     * 电脑版帖子页（Discuz 桌面模板）。电脑网页没有 JSON 接口，这里解析首帖 HTML；
     * 解析不到时返回 null，让调用方退回移动 API。
     */
    private suspend fun getDesktopThread(id: String): ApiVariables? {
        val now = System.currentTimeMillis()
        desktopThreadCache[id]?.takeIf { now - it.first < DESKTOP_THREAD_TTL_MS }?.let { return it.second }
        val url = "$baseUrl/forum.php?mod=viewthread&tid=$id&mobile=no"
        val html = fetchHtmlViaWebView(url) { body ->
            body.contains("postmessage_") ||
                body.contains("thread_subject") ||
                body.contains("class=\"t_f\"") ||
                body.contains("class='t_f'")
        } ?: return null
        if (looksLikeChallenge(html)) return null
        val document = Jsoup.parse(html, baseUrl)
        if (isChallengePage(document)) return null
        if (document.selectFirst("a[href*='action=logout']") == null) return null
        val content = document.selectFirst("td.t_f") ?: return null
        if (content.html().isBlank()) return null
        val subject = document.selectFirst("#thread_subject")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: document.title().substringBefore(" - ").trim().takeIf { it.isNotEmpty() }
            ?: return null
        val author = document.selectFirst(".authi a.xw1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
        val dateText = document.selectFirst(".authi em")?.text().orEmpty()
        val dateline = parseDesktopDate(dateText)
        val attachments = parseDesktopAttachments(document)
        val attachmentsJson = buildJsonArray {
            for (attachment in attachments) {
                add(
                    buildJsonObject {
                        attachment.aid?.let { put("aid", it) }
                        attachment.filename?.let { put("filename", it) }
                        attachment.attachment?.let { put("attachment", it) }
                        attachment.url?.let { put("url", it) }
                        attachment.isimage?.let { put("isimage", it) }
                        attachment.attachsize?.let { put("attachsize", it) }
                        attachment.price?.let { put("price", it) }
                        attachment.payed?.let { put("payed", it) }
                    },
                )
            }
        }
        val post = ApiPost(
            pid = content.id().removePrefix("postmessage_").takeIf { it.isNotEmpty() },
            first = "1",
            author = author,
            message = content.html(),
            dbdateline = dateline,
            attachments = attachmentsJson,
        )
        val thread = ApiThread(
            tid = id,
            subject = subject,
            author = author,
            dateline = dateline,
            fid = document.selectFirst("input[name=fid]")?.attr("value")?.takeIf { it.isNotBlank() },
        )
        val boardName = document.selectFirst("#pt .xs2 a, .bm .xs2 a")?.text()?.trim()?.takeIf { it.isNotEmpty() }
        val result = ApiVariables(
            readaccess = "0",
            forum = boardName?.let { ApiForum(name = it) },
            thread = thread,
            postlist = listOf(post),
        )
        if (desktopThreadCache.size >= 16) desktopThreadCache.clear()
        desktopThreadCache[id] = now to result
        return result
    }

    private fun parseDesktopDate(text: String): String? {
        val match = Regex("(\\d{4})-(\\d{1,2})-(\\d{1,2})(?:\\s+(\\d{1,2}):(\\d{2}))?")
            .find(text) ?: return null
        val day = "${match.groupValues[1]}-${match.groupValues[2].padStart(2, '0')}-" +
            match.groupValues[3].padStart(2, '0')
        val time = if (match.groupValues[4].isNotEmpty()) {
            "${match.groupValues[4].padStart(2, '0')}:${match.groupValues[5]}"
        } else {
            "00:00"
        }
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        format.timeZone = TimeZone.getTimeZone("Asia/Shanghai")
        val millis = runCatching { format.parse("$day $time")?.time }.getOrNull() ?: return null
        return (millis / 1000).toString()
    }

    private fun parseDesktopAttachments(document: Document): List<ApiAttachment> {
        val result = ArrayList<ApiAttachment>()
        for (block in document.select("dl.tattl, div.tattl")) {
            val link = block.selectFirst("a[href*=mod=attachment], a[href*=attachment]") ?: continue
            val href = link.absUrl("href").ifBlank { link.attr("href") }
            if (href.isBlank()) continue
            val filename = link.text().trim().ifBlank { link.attr("title").trim() }
            val aid = Regex("[?&]aid=(\\d+)").find(href)?.groupValues?.getOrNull(1)
            val info = block.selectFirst("dd")?.text().orEmpty()
            val size = Regex("\\d+(?:\\.\\d+)?\\s*(?:KB|MB|GB|B)", RegexOption.IGNORE_CASE)
                .find(info)?.value
            val price = if (info.contains("售价") || info.contains("价格")) {
                Regex("(\\d+)").find(info)?.groupValues?.getOrNull(1)
            } else {
                null
            }
            val payed = if (info.contains("已购买")) "1" else null
            val ext = filename.substringAfterLast('.', "").lowercase(Locale.US)
            val isimage = if (ext in IMAGE_EXTENSIONS) "1" else "0"
            result.add(
                ApiAttachment(
                    aid = aid,
                    filename = filename.takeIf { it.isNotEmpty() },
                    attachment = href,
                    url = baseUrl,
                    isimage = isimage,
                    attachsize = size,
                    price = price,
                    payed = payed,
                ),
            )
        }
        return result
    }

    private fun buildThreadAnime(
        anime: SAnime,
        id: String,
        thread: ApiThread,
        firstPost: ApiPost?,
        content: Element,
        attachments: List<ApiAttachment>,
        images: List<String>,
        readaccess: Long,
    ): SAnime {
        val boardName = anime.genre?.substringBefore(',')?.trim()?.takeIf { it.isNotEmpty() }
            ?: thread.fid?.toIntOrNull()?.let { BOARD_NAMES_BY_ID[it] }
        val author = thread.author?.trim()?.takeIf { it.isNotEmpty() }
            ?: firstPost?.author?.trim()?.takeIf { it.isNotEmpty() }
        val published = formatDate(thread.dateline?.toLongOrNull())
        val body = plainText(content.html())
        val bodyText = if (body.length > DESCRIPTION_LIMIT) {
            body.take(DESCRIPTION_LIMIT) + "…"
        } else {
            body
        }

        val description = buildString {
            if (!boardName.isNullOrBlank()) append("版块：").append(boardName).append('\n')
            if (!author.isNullOrBlank()) append("作者：").append(author).append('\n')
            if (published.isNotEmpty()) append("发布：").append(published).append('\n')
            if (isNotEmpty()) append('\n')
            append(bodyText.ifBlank { "（正文为空，可能只有图片、隐藏内容或附件。）" })

            if (attachments.isNotEmpty()) {
                append("\n\n附件：")
                for (attachment in attachments) {
                    val name = attachment.filename?.trim()?.takeIf { it.isNotEmpty() }
                        ?: "附件 ${attachment.aid.orEmpty()}".trim()
                    val size = attachment.attachsize?.trim()?.takeIf { it.isNotEmpty() }
                    append("\n- ").append(name)
                    if (size != null) append("（").append(size).append("）")
                    when {
                        !attachmentReadable(attachment, readaccess) -> append("【需原帖阅读权限】")
                        !attachmentVisible(attachment, readaccess) -> append("【需在原帖购买】")
                    }
                }
            }

            append("\n\n原帖：").append(threadUrl(id))
            append("\n（图片 / GIF 已列在剧集；附件、网盘链接和隐藏内容请点右上角在 WebView 打开原帖查看。）")
        }

        return SAnime.create().apply {
            url = threadPath(id)
            title = cleanTitle(thread.subject).ifBlank { "ZodGame #$id" }
            this.author = author
            genre = boardName
            thumbnail_url = images.firstOrNull() ?: anime.thumbnail_url
            this.description = description
            status = SAnime.COMPLETED
            update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
            initialized = true
        }
    }

    private fun parseThreadEpisodes(
        content: Element,
        attachments: List<ApiAttachment>,
        images: List<String>,
        readaccess: Long,
    ): List<SEpisode> {
        val urls = LinkedHashSet<String>()
        urls.addAll(images)
        urls.addAll(imageAttachmentUrls(attachments, readaccess))
        urls.addAll(videoUrls(content))

        return urls.take(MAX_PREVIEWS).mapIndexed { index, url ->
            SEpisode.create().apply {
                this.url = url
                name = mediaName(url, index + 1)
                episode_number = (index + 1).toFloat()
                scanlator = NAME
            }
        }
    }

    // ============================== 播放 ==============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        if (episode.url.isBlank()) return emptyList()
        return listOf(
            Hoster(
                hosterUrl = episode.url,
                hosterName = episode.name.ifBlank { NAME },
            ),
        )
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        if (url.isBlank()) return emptyList()
        return listOf(
            Video(
                videoUrl = url,
                videoTitle = hoster.hosterName.ifBlank { mediaName(url, 1) },
                headers = mediaHeaders(url),
            ),
        )
    }

    // ============================== 网络 ==============================

    private suspend fun getApi(url: String): ApiVariables {
        var attempt = 0
        var webViewTried = false
        var webViewNote: String? = null
        while (true) {
            val response = apiClient.get(
                url,
                headers,
                cacheControl = CacheControl.FORCE_NETWORK,
                ensureSuccess = false,
            )
            val code = response.code
            var body = response.use { it.body.string() }
            val challenged = response.header("cf-mitigated")?.contains("challenge", ignoreCase = true) == true
            val apiVersion = response.header("X-Zod-Api-Version") ?: "4"
            val contentType = response.header("Content-Type")
            val server = response.header("Server")
            var fromWebView = false

            // OkHttp 被 Cloudflare 拦成 HTML 时（常见的是一段 JS 挑战脚本），改用 WebView 同源 fetch。
            if (hasLoginCookie() && !webViewTried &&
                (challenged || looksLikeChallenge(body) || !body.trimStart().startsWith("{"))
            ) {
                webViewTried = true
                // 拦截器在 v4 返回空白/HTML 时会自动改请求 v1；WebView 兜底也要沿用最终版本，
                // 否则这里再请求 v4 仍可能拿到空白页。
                val versions = buildList {
                    add(apiVersion)
                    // v4 对带图片附件的帖子可能返回空白；WebView 请求 v4 失败时再试 v1。
                    if (url.contains("module=viewthread") && apiVersion != "1") add("1")
                }
                for (version in versions) {
                    val fallbackUrl = runCatching {
                        url.toHttpUrl().newBuilder().setQueryParameter("version", version).build().toString()
                    }.getOrDefault(url)
                    val webBody = fetchJsonViaWebView(
                        fallbackUrl,
                        if (versions.size > 1) 15_000L else 25_000L,
                    )
                    if (webBody != null) {
                        webViewNote = webBody.replace(Regex("\\s+"), " ").trim().take(60)
                    }
                    if (webBody != null && webBody.trimStart().startsWith("{")) {
                        body = webBody
                        fromWebView = true
                        break
                    }
                }
            }

            if (!fromWebView) {
                if (!response.isSuccessful) {
                    if (challenged || looksLikeChallenge(body)) {
                        throw Exception(
                            withWebViewNote(cloudflareMessage(code), webViewTried, webViewNote),
                        )
                    }
                    if (code == 429) throw Exception(RATE_LIMIT_MESSAGE)
                    if (body.isBlank()) throw Exception("ZodGame：接口 HTTP $code（空响应）")
                    throw Exception(htmlResponseMessage(code, body, contentType, server, apiVersion))
                }
                if (challenged || looksLikeChallenge(body)) {
                    throw Exception(withWebViewNote(cloudflareMessage(code), webViewTried, webViewNote))
                }
                if (!body.trimStart().startsWith("{")) {
                    // 还有登录 Cookie 时，网页响应更可能是站点临时限制/会话失效，而不是从未登录。
                    // 已经自动降级过 v1 就不再重复请求，避免越试越久。
                    if (hasLoginCookie() && apiVersion != "1" && attempt < MAX_API_RETRIES) {
                        attempt++
                        delay(if (attempt == 1) 500 else 1_000)
                        continue
                    }
                    val baseMessage = if (hasLoginCookie()) {
                        htmlResponseMessage(code, body, contentType, server, apiVersion)
                    } else {
                        loginMessage()
                    }
                    throw Exception(withWebViewNote(baseMessage, webViewTried, webViewNote))
                }
            }

            val payload = body.trimStart().parseAs<ApiResponse>(json)
            if (payload.error == "to_login") {
                if (!hasLoginCookie()) throw Exception(loginMessage())
                // WebView 里的登录 Cookie 还在，说明是站点把短时间内的密集请求临时当成未登录。
                if (attempt < MAX_API_RETRIES) {
                    attempt++
                    delay(if (attempt == 1) 500 else 1_000)
                    continue
                }
                throw Exception(RATE_LIMIT_MESSAGE)
            }

            payload.message?.let { message ->
                val text = plainText(message.messagestr.orEmpty())
                    .removePrefix("mobile:")
                    .trim()
                if (text.isNotBlank()) {
                    if (text.contains("积分不足") || text.contains("禁言")) {
                        throw BoardUnavailableException(NO_ACCESS_MESSAGE)
                    }
                    if (text.contains("登录")) throw Exception(loginMessage())
                    if (text.contains("频繁") || text.contains("稍后")) {
                        throw Exception(RATE_LIMIT_MESSAGE)
                    }
                    throw Exception("ZodGame：$text")
                }
            }
            if (!payload.error.isNullOrBlank()) {
                throw Exception("ZodGame：${payload.error}")
            }

            val result = payload.variables ?: throw Exception("ZodGame：接口返回为空")
            result.forum?.let { forum ->
                val fid = forum.fid?.toIntOrNull()
                val icon = iconUrl(forum.icon)
                if (fid != null && icon != null) boardIcons[fid] = icon
            }
            return result
        }
    }

    private fun withWebViewNote(message: String, tried: Boolean, note: String?): String =
        if (!tried) {
            message
        } else {
            message + (note?.let { "（WebView 返回：$it）" } ?: "（WebView 没有返回数据）")
        }

    private suspend fun fetchHtmlViaWebView(
        url: String,
        timeoutMs: Long = 20_000L,
        ready: (String) -> Boolean,
    ): String? = try {
        webViewFetcher.fetchHtml(url, timeoutMs, ready)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private suspend fun fetchJsonViaWebView(url: String, timeoutMs: Long = 25_000L): String? = try {
        webViewFetcher.fetchJson(url, timeoutMs)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private fun fetchViaWebViewBlocking(url: String, timeoutMs: Long): String? = runCatching {
        runBlocking { webViewFetcher.fetchJson(url, timeoutMs) }
    }.getOrNull()

    private fun cloudflareMessage(code: Int? = null): String =
        if (code == null) {
            CLOUDFLARE_MESSAGE
        } else {
            CLOUDFLARE_MESSAGE.replace("拦住，", "拦住（HTTP $code），")
        }

    /**
     * 只把真正的 Cloudflare 挑战页当成挑战。
     *
     * ZodGame 的普通页面也会加载 /cdn-cgi/challenge-platform/scripts/jsd/main.js，
     * 但页面标题仍然是正常的；只看 challenge-platform 会把普通 HTML 响应误报成已被拦截，
     * 例如接口跳转到登录页时就会给出错误的 Cloudflare 提示。
     */
    private fun looksLikeChallenge(body: String): Boolean {
        val trimmed = body.trimStart()
        if (!trimmed.startsWith("<")) return false
        // 接口被 Cloudflare 挑战时可能只返回一段 <script>_xxx = ...</script>，没有标题和 html 标签。
        if (trimmed.startsWith("<script", ignoreCase = true) &&
            !trimmed.contains("<html", ignoreCase = true)
        ) {
            return true
        }
        return isChallengePage(Jsoup.parse(body, baseUrl))
    }

    private fun isChallengePage(document: Document): Boolean {
        val title = document.title()
        return title.contains("Just a moment", ignoreCase = true) ||
            title.contains("Attention Required", ignoreCase = true) ||
            title.contains("请稍候") ||
            title.contains("Checking your browser", ignoreCase = true) ||
            title.contains("Sorry, you have been blocked", ignoreCase = true) ||
            document.outerHtml().contains("_cf_chl_opt") ||
            document.selectFirst(
                "form#challenge-form, #challenge-form, #challenge-stage, #challenge-running, " +
                    ".cf-browser-verification, #challenge-error-text",
            ) != null
    }

    private fun htmlResponseMessage(
        code: Int,
        body: String,
        contentType: String? = null,
        server: String? = null,
        apiVersion: String = "4",
    ): String {
        val document = runCatching { Jsoup.parse(body, baseUrl) }.getOrNull()
        val title = document?.title()?.trim().orEmpty().take(40)
        val text = document?.text()?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        val raw = body.replace(Regex("\\s+"), " ").trim()
        val empty = raw.isEmpty()
        val kind = when {
            empty -> "空响应"
            text.contains("频繁") || text.contains("稍后") -> "限流页"
            text.contains("尚未登录") || text.contains("请登录") || title.contains("登录") -> "登录页"
            text.contains("没有权限") || text.contains("权限") -> "权限页"
            else -> "网页"
        }
        val detail = buildList {
            add("HTTP $code")
            contentType?.substringBefore(';')?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
            if (empty) add("0 字节") else add("${body.length} 字")
            server?.trim()?.takeIf { it.isNotEmpty() }?.take(40)?.let { add(it) }
            add("API v$apiVersion")
            if (!empty) {
                add("标题：${title.ifBlank { "无标题" }}")
                val snippet = if (text.isNotBlank()) text.take(40) else raw.take(40)
                if (snippet.isNotBlank()) add("正文：$snippet")
            }
        }.joinToString("，")
        if (empty) {
            return "ZodGame：接口返回空响应（$detail）。可能是站点接口出错或临时限制；" +
                "请稍后重试，或到 WebView 重新登录。"
        }
        return "ZodGame：接口返回${kind}而不是数据（$detail）。" +
            "可能是登录态未同步或站点临时限制；请稍后再试，或到 WebView 重新登录。"
    }

    private fun formatDate(seconds: Long?): String {
        if (seconds == null) return ""
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        format.timeZone = TimeZone.getTimeZone("Asia/Shanghai")
        return format.format(Date(seconds * 1000))
    }

    // ============================== 解析工具 ==============================

    private fun cleanTitle(raw: String?): String = Jsoup.parse(raw.orEmpty()).text().trim()

    private fun plainText(html: String): String {
        val text = runCatching {
            Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY).toString()
        }.getOrDefault(html)
        return text
            .replace('\u00A0', ' ')
            .lines()
            .joinToString("\n") { it.trim() }
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
    }

    private fun imageUrls(content: Element): List<String> {
        val urls = LinkedHashSet<String>()
        for (image in content.select("img")) {
            val raw = image.attr("file")
                .ifBlank { image.attr("zoomfile") }
                .ifBlank { image.attr("data-original-src") }
                .ifBlank { image.attr("data-src") }
                .ifBlank { image.attr("src") }
            val url = absoluteUrl(raw) ?: continue
            if (isUiImage(url)) continue
            urls.add(url)
        }
        return urls.toList()
    }

    private fun iconUrl(raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() }?.let { absoluteUrl(it) ?: it }

    private fun videoUrls(content: Element): List<String> {
        val urls = LinkedHashSet<String>()
        for (link in content.select("a[href]")) {
            val url = absoluteUrl(link.attr("href")) ?: continue
            if (VIDEO_REGEX.containsMatchIn(url)) urls.add(url)
        }
        for (video in content.select("video[src], video source[src], video[data-src]")) {
            val raw = video.attr("src").ifBlank { video.attr("data-src") }
            val url = absoluteUrl(raw) ?: continue
            if (VIDEO_REGEX.containsMatchIn(url)) urls.add(url)
        }
        return urls.toList()
    }

    private fun absoluteUrl(raw: String): String? {
        val value = raw.trim().removePrefix("./")
        if (value.isEmpty()) return null
        val lower = value.lowercase(Locale.US)
        if (lower.startsWith("data:", true) || lower.startsWith("javascript:", true) ||
            lower.startsWith("about:", true) || lower.startsWith("mailto:", true) ||
            value.startsWith("#")
        ) {
            return null
        }
        return when {
            value.startsWith("//") -> "https:$value"
            lower.startsWith("https://") || lower.startsWith("http://") -> value
            value.startsWith("/") -> baseUrl + value
            else -> "$baseUrl/$value"
        }
    }

    private fun isUiImage(url: String): Boolean =
        url.contains("/static/image/", ignoreCase = true) ||
            url.contains("smallface", ignoreCase = true) ||
            url.contains("smiley", ignoreCase = true) ||
            url.contains("/smilies/", ignoreCase = true) ||
            url.contains("/filetype/", ignoreCase = true)

    private fun mediaName(url: String, index: Int): String = when {
        url.contains(".gif", ignoreCase = true) -> "GIF $index"
        VIDEO_REGEX.containsMatchIn(url) -> "视频 $index"
        else -> "图片 $index"
    }

    private fun mediaHeaders(url: String): Headers {
        if (!url.contains("zodgame.xyz", ignoreCase = true)) return headers
        val cookie = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull().orEmpty()
        if (cookie.isBlank()) return headers
        return headers.newBuilder().set("Cookie", cookie).build()
    }

    private fun attachmentsOf(element: JsonElement?): List<ApiAttachment> {
        val nodes = when (element) {
            is JsonObject -> element.values.toList()
            is JsonArray -> element.toList()
            else -> emptyList()
        }
        return nodes.mapNotNull { node ->
            runCatching { node.parseAs<ApiAttachment>(json) }.getOrNull()
        }
    }

    private fun attachmentVisible(attachment: ApiAttachment, readaccess: Long): Boolean {
        val price = attachment.price?.toLongOrNull() ?: 0L
        return attachmentReadable(attachment, readaccess) && (price <= 0L || attachment.payed == "1")
    }

    private fun attachmentReadable(attachment: ApiAttachment, readaccess: Long): Boolean =
        (attachment.readperm?.toLongOrNull() ?: 0L) <= readaccess

    private fun attachmentUrl(attachment: ApiAttachment): String? =
        attachmentUrl(attachment.attachment, attachment.url)

    private fun attachmentUrl(path: String?, base: String?): String? {
        val value = path?.trim().orEmpty()
        if (value.isEmpty()) return null
        val lower = value.lowercase(Locale.US)
        if (lower.startsWith("http://") || lower.startsWith("https://") || value.startsWith("//")) {
            return absoluteUrl(value)
        }

        val prefix = base?.trim().orEmpty().ifBlank { "data/attachment/forum/" }
        val prefixLower = prefix.lowercase(Locale.US)
        return if (prefixLower.startsWith("http://") || prefixLower.startsWith("https://") ||
            prefix.startsWith("//")
        ) {
            val root = absoluteUrl(prefix) ?: return null
            root.trimEnd('/') + "/" + value.trimStart('/')
        } else {
            "$baseUrl/${prefix.trim('/')}/${value.trimStart('/')}"
        }
    }

    private fun imageAttachmentUrls(attachments: List<ApiAttachment>, readaccess: Long): List<String> =
        attachments
            .filter { it.isimage == "1" && attachmentVisible(it, readaccess) }
            .mapNotNull { attachmentUrl(it) }

    private fun imageAttachmentUrlsFromJson(attachments: Any?, readaccess: Long): List<String> {
        val nodes = ArrayList<JSONObject>()
        when (attachments) {
            is JSONObject -> {
                val keys = attachments.keys()
                while (keys.hasNext()) {
                    attachments.optJSONObject(keys.next())?.let(nodes::add)
                }
            }
            is JSONArray -> {
                for (index in 0 until attachments.length()) {
                    attachments.optJSONObject(index)?.let(nodes::add)
                }
            }
        }

        return nodes.mapNotNull { node ->
            if (node.optString("isimage") != "1") return@mapNotNull null
            val readperm = node.optString("readperm").toLongOrNull() ?: 0L
            if (readperm > readaccess) return@mapNotNull null
            val price = node.optString("price").toLongOrNull() ?: 0L
            val payed = node.optString("payed")
            if (price > 0L && payed != "1") return@mapNotNull null
            attachmentUrl(node.optString("attachment"), node.optString("url"))
        }
    }

    private fun coverUrl(tid: String): String? =
        runCatching { imageServer.urlFor(threadApiUrl(tid)) }.getOrNull()

    /** 图片代理拿到帖子 JSON 后，取首帖第一张非表情图（没有则取图片附件）并返回图片字节。 */
    private fun coverBytes(apiBytes: ByteArray): ByteArray? {
        val root = runCatching { JSONObject(String(apiBytes, Charsets.UTF_8)) }.getOrNull()
            ?: return null
        val variables = root.optJSONObject("Variables") ?: return null
        val posts = variables.optJSONArray("postlist") ?: return null
        val post = posts.optJSONObject(0) ?: return null

        val content = Jsoup.parse(post.optString("message"), baseUrl)
        val readaccess = variables.optString("readaccess").toLongOrNull() ?: 0L
        val imageUrl = imageUrls(content).firstOrNull()
            ?: imageAttachmentUrlsFromJson(post.opt("attachments"), readaccess).firstOrNull()
            ?: return null
        return fetchImageBytes(imageUrl)
    }

    private fun fetchImageBytes(url: String): ByteArray? = runCatching {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", webViewUserAgent)
            .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
            .header("Referer", "$baseUrl/")
        if (url.contains("zodgame.xyz", ignoreCase = true)) {
            val cookie = runCatching { CookieManager.getInstance().getCookie(url) }
                .getOrNull()
                .orEmpty()
            if (cookie.isNotBlank()) builder.header("Cookie", cookie)
        }
        imageClient.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val bytes = response.body.bytes()
            bytes.takeIf(::looksLikeImage)
        }
    }.getOrNull()

    private fun looksLikeImage(bytes: ByteArray): Boolean = when {
        bytes.size > 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> true
        bytes.size > 8 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() -> true
        bytes.size > 6 && bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() -> true
        bytes.size > 12 && bytes.copyOfRange(0, 4).contentEquals("RIFF".toByteArray()) &&
            bytes.copyOfRange(8, 12).contentEquals("WEBP".toByteArray()) -> true
        bytes.size > 2 && bytes[0] == 'B'.code.toByte() && bytes[1] == 'M'.code.toByte() -> true
        bytes.size > 12 && bytes.copyOfRange(4, 8).contentEquals("ftyp".toByteArray()) -> true
        else -> false
    }

    private fun boardApiUrl(board: Int, sort: String, page: Int, tpp: Int): String =
        "$baseUrl/api/mobile/index.php?version=4&module=forumdisplay&fid=$board" +
            "&orderby=$sort&ascdesc=desc&page=$page&tpp=$tpp"

    private fun threadApiUrl(id: String): String =
        "$baseUrl/api/mobile/index.php?version=4&module=viewthread&tid=$id"

    private fun threadPath(id: String): String = "/forum.php?mod=viewthread&tid=$id"

    private fun threadUrl(id: String): String = "$baseUrl/forum.php?mod=viewthread&tid=$id"

    private fun tidOf(url: String): String {
        TID_REGEX.find(url)?.let { return it.groupValues[1] }
        throw Exception("ZodGame：无效的帖子地址")
    }

    private fun boardOf(filters: AnimeFilterList): Int {
        val state = filters.filterIsInstance<BoardFilter>().firstOrNull()?.state ?: 0
        return BOARD_IDS.getOrNull(state) ?: 0
    }

    private fun sortOf(filters: AnimeFilterList): String {
        val state = filters.filterIsInstance<SortFilter>().firstOrNull()?.state ?: 0
        return SORT_VALUES.getOrNull(state) ?: "lastpost"
    }

    private fun timeOf(filters: AnimeFilterList): String {
        val state = filters.filterIsInstance<TimeFilter>().firstOrNull()?.state ?: 0
        return TIME_VALUES.getOrNull(state) ?: "0"
    }

    // ============================== 数据 ==============================

    private data class FeedBoard(
        val id: Int,
        val name: String,
        val tpp: Int,
        val maxPages: Int,
    )

    private data class FeedEntry(
        val tid: String,
        val title: String,
        val author: String?,
        val boardName: String,
        val replies: Int,
        val views: Int,
        val postDate: Long,
        val lastPost: Long,
        val icon: String?,
    )

    private fun FeedEntry.toAnime(): SAnime = SAnime.create().apply {
        val entry = this@toAnime
        url = "/forum.php?mod=viewthread&tid=${entry.tid}"
        title = cleanTitle(entry.title).ifBlank { "ZodGame #${entry.tid}" }
        author = entry.author
        genre = entry.boardName
        description = "ZodGame · ${entry.boardName}"
        thumbnail_url = coverUrl(entry.tid) ?: entry.icon
        status = SAnime.COMPLETED
        update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
        initialized = false
    }

    private data class SearchPagination(
        val maxPage: Int,
        val pageTemplate: String?,
    )

    private data class SearchSession(
        val pageTemplate: String?,
        val maxPage: Int,
    )

    private class BoardUnavailableException(message: String) : Exception(message)

    private data class SignResult(
        val success: Boolean,
        val message: String,
        val detail: String = "",
    )

    private class BoardFilter : AnimeFilter.Select<String>("版块", BOARD_NAMES)

    private class SortFilter : AnimeFilter.Select<String>("排序", SORT_NAMES)

    private class TimeFilter : AnimeFilter.Select<String>("时间", TIME_NAMES)

    companion object {
        private const val NAME = "ZodGame"
        private const val SIGN_PAGE_PATH = "plugin.php?id=dsu_paulsign:sign&mobile=no"
        private const val PREF_AUTO_SIGN = "auto_sign"
        private const val PREF_LAST_SIGN = "last_sign_day"
        private const val PREF_SIGN_STATUS = "sign_status"
        private const val PREF_SIGN_DETAIL = "sign_detail"
        private const val PREF_LOGIN_USER = "login_user"
        private const val PREF_LOGIN_PASS = "login_pass"
        private const val PREF_LOGIN_STATUS = "login_status"
        private const val PREF_LOGIN_DETAIL = "login_detail"
        private const val FALLBACK_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val DESCRIPTION_LIMIT = 3500
        private const val MAX_PREVIEWS = 80
        private const val PAGE_SIZE = 50
        private const val BOARD_PAGE_SIZE = 50
        private const val MAX_SEARCH_SESSIONS = 12
        private const val FEED_WINDOW_SECONDS = 7L * 24 * 60 * 60
        private const val FEED_CACHE_TTL_MS = 60_000L
        private const val FEED_CONCURRENCY = 6
        private const val SEARCH_INTERVAL_MS = 30_500L
        private const val COVER_PORT = 18948
        private const val IMAGE_TIMEOUT_SECONDS = 45L

        private const val LOGIN_MESSAGE =
            "ZodGame：还没有登录。请点右上角在 WebView 打开 ZodGame 并登录" +
                "（Cloudflare 验证也在 WebView 里完成，扩展共用登录状态），" +
                "或在插件设置里填账号密码后点「账号密码登录」，然后回来刷新。"
        private const val CLOUDFLARE_MESSAGE =
            "ZodGame：接口请求被 Cloudflare 拦住，请先在 Aniyomi 的 WebView 打开 ZodGame 完成验证，再回来刷新。"
        private const val RATE_LIMIT_MESSAGE =
            "ZodGame：访问太快，站点临时把接口请求当成未登录。请等一会儿再刷新；" +
                "如果一直这样，请在 WebView 重新登录。"
        private const val MAX_API_RETRIES = 2
        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "avif")
        private const val DESKTOP_THREAD_TTL_MS = 10 * 60 * 1000L
        private const val NO_ACCESS_MESSAGE =
            "ZodGame：当前账号等级不足（资源区通常需要 Lv.2）或处于禁言状态。"

        private val TID_REGEX = Regex("tid[=-](\\d+)")
        private val FID_REGEX = Regex("fid=(\\d+)")
        private val ATTACH_TAG_REGEX = Regex(
            "\\[attach\\]\\d+\\[/attach\\]|\\[attachimg\\]\\d+\\[/attachimg\\]",
            RegexOption.IGNORE_CASE,
        )
        private val SEARCH_PAGE_QUERY_REGEX = Regex("([?&]page=)(\\d+)")
        private val VIDEO_REGEX = Regex(
            """\.(?:mp4|webm|m3u8)(?:[?#].*)?$""",
            RegexOption.IGNORE_CASE,
        )

        private val FEED_BOARDS = listOf(
            FeedBoard(13, "绅士游戏集散地", 200, 3),
            FeedBoard(10, "3D动画&CG分享", 200, 3),
            FeedBoard(100, "日系3D游戏专区", 200, 3),
            FeedBoard(68, "欧美3D游戏专区", 200, 3),
            FeedBoard(104, "游戏广场", 200, 3),
            FeedBoard(102, "VAM 专区", 200, 3),
            FeedBoard(106, "Honey Select2", 100, 2),
            FeedBoard(98, "恋爱活动", 100, 2),
            FeedBoard(145, "甘夏之地", 100, 2),
            FeedBoard(75, "3D定制女仆专区", 100, 2),
            FeedBoard(12, "萌你妹果园", 100, 2),
            FeedBoard(25, "CG同萌", 50, 2),
            FeedBoard(111, "MMD专区", 50, 2),
            FeedBoard(96, "Comic Market", 50, 2),
            FeedBoard(36, "动漫园地", 50, 2),
            FeedBoard(132, "Fallen Doll讨论区", 50, 2),
            FeedBoard(142, "夏のサカり", 50, 2),
            FeedBoard(143, "爱语心通", 50, 2),
            FeedBoard(138, "夏日狂欢", 50, 2),
            FeedBoard(136, "Honey Come", 50, 2),
            FeedBoard(127, "恋活！Sunshine", 50, 2),
            FeedBoard(82, "Honey Select", 50, 2),
            FeedBoard(133, "Room Girl", 50, 2),
            FeedBoard(99, "AI少女", 50, 2),
            FeedBoard(97, "欲望工坊", 50, 2),
            FeedBoard(67, "人工学园2", 50, 2),
            FeedBoard(93, "Play Home", 50, 2),
            FeedBoard(2, "I社历代", 50, 2),
            FeedBoard(4, "MOD&插件制作交流", 50, 2),
            FeedBoard(135, "ILL资讯区", 50, 2),
            FeedBoard(119, "综合游戏资讯", 50, 2),
        )

        private val BOARD_NAMES = arrayOf(
            "全部版块",
            "游戏广场", "VAM 专区", "Honey Select2", "恋爱活动", "甘夏之地",
            "3D定制女仆专区", "萌你妹果园", "CG同萌", "MMD专区", "Comic Market",
            "动漫园地", "绅士游戏集散地", "3D动画&CG分享", "日系3D游戏专区",
            "欧美3D游戏专区", "Fallen Doll讨论区", "夏のサカり", "爱语心通",
            "夏日狂欢", "Honey Come", "恋活！Sunshine", "Honey Select", "Room Girl",
            "AI少女", "欲望工坊", "人工学园2", "Play Home", "I社历代",
            "MOD&插件制作交流", "ILL资讯区", "综合游戏资讯", "裸奔求物公园",
            "I社求物及咨询区",
        )

        private val BOARD_IDS = intArrayOf(
            0,
            104, 102, 106, 98, 145, 75, 12, 25, 111, 96, 36,
            13, 10, 100, 68, 132, 142, 143, 138, 136, 127, 82, 133,
            99, 97, 67, 93, 2, 4, 135, 119, 110, 109,
        )

        private val BOARD_NAMES_BY_ID = BOARD_IDS.drop(1)
            .zip(BOARD_NAMES.drop(1))
            .toMap()

        private val SORT_NAMES = arrayOf("最后回复", "最新发帖", "回复最多", "浏览最多")
        private val SORT_VALUES = arrayOf("lastpost", "dateline", "replies", "views")

        private val TIME_NAMES = arrayOf("不限时间", "1天内", "1周内", "1个月内", "3个月内", "1年内")
        private val TIME_VALUES = arrayOf("0", "86400", "604800", "2592000", "7776000", "31536000")
    }
}
