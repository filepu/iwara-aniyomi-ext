package eu.kanade.tachiyomi.animeextension.all.jiushengku

import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import android.text.Html
import android.webkit.CookieManager
import android.webkit.WebSettings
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
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.applicationContext
import keiyoushi.utils.delegate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 玖生库资源站源。
 *
 * - 列表、搜索使用 WordPress REST 接口；首页「阅读榜」作为热门。
 * - 帖子 = 番剧，正文预览图 / 视频 = 剧集。
 * - 支持每日自动签到和设置页手动签到，使用 Aniyomi WebView 的登录态，不保存账号密码。
 * - 列表封面优先用正文首图；正文没有图片时，由本机图片代理读取文章头图。
 * - 下载地址通常在付费或积分隐藏区，扩展不绕过限制；请在 WebView 打开原帖查看。
 */
@Source
class JiuShengKu(
    override val lang: String,
    override val id: Long,
) : AniSource(),
    ConfigurableAnimeSource {

    override val name = "玖生库"
    override val baseUrl = "https://jiushengku.com"
    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private val autoSignPref by preferences.delegate(PREF_AUTO_SIGN, true)
    private var lastSignPref by preferences.delegate(PREF_LAST_SIGN, 0L)
    private var signStatusPref by preferences.delegate(PREF_SIGN_STATUS, "")
    private var signDetailPref by preferences.delegate(PREF_SIGN_DETAIL, "")
    private var signStatusPreference: Preference? = null
    private val signRunning = AtomicBoolean(false)
    private val signLock = Any()

    private val webViewUserAgent: String by lazy {
        runCatching { WebSettings.getDefaultUserAgent(applicationContext) }
            .getOrDefault(FALLBACK_USER_AGENT)
    }

    private val imageClient by lazy {
        client.newBuilder()
            .callTimeout(IMAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    private val imageServer by lazy {
        ImageServerManager(
            client = imageClient,
            userAgent = webViewUserAgent,
            referer = "$baseUrl/",
            preferredPort = COVER_PORT,
            maxCacheEntries = 16,
            accept = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            transform = ::coverBytes,
            validateRemote = { it.startsWith("$baseUrl/archives/") && ARCHIVE_ID_REGEX.containsMatchIn(it) },
        )
    }

    init {
        runCatching { imageServer.ensureStarted() }
    }

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val apiHeaders: Headers by lazy {
        headers.newBuilder()
            .set("Accept", "application/json, */*;q=0.1")
            .set("Referer", "$baseUrl/")
            .build()
    }

    private val signHeaders: Headers by lazy {
        headers.newBuilder()
            .set("Accept", "application/json, */*;q=0.1")
            .set("Referer", "$baseUrl/")
            .set("Origin", baseUrl)
            .set("X-Requested-With", "XMLHttpRequest")
            .build()
    }

    // ============================== 列表 ==============================

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", webViewUserAgent)
        .set("Referer", "$baseUrl/")
        .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .set("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("列表来自 WordPress 接口，封面取正文首图，正文无图时取文章头图；下载地址和隐藏内容需在 WebView 登录并按站点要求查看。热门取自首页阅读榜（最多 6 条）。"),
        BoardFilter(),
        SortFilter(),
        TimeFilter(),
    )

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        if (page <= 1) maybeDailySign()
        if (page > 1) return AnimesPage(emptyList(), false)
        val items = parseHotPosts(getDocument(baseUrl))
        if (items.isNotEmpty()) return AnimesPage(items, false)
        return postsPage(page, "", 0, "date", 0)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        if (page <= 1) maybeDailySign()
        return postsPage(page, "", 0, "date", 0)
    }

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        if (page <= 1) maybeDailySign()
        val board = boardOf(filters)
        val sort = sortOf(filters)
        val days = timeOf(filters)
        return postsPage(page, query.trim(), board, sort, days)
    }

    // ============================== 签到 ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val context = screen.context
        screen.addSwitchPreference(
            key = PREF_AUTO_SIGN,
            default = true,
            title = "自动签到",
            summary = "每天第一次刷列表时自动签到（使用 Aniyomi WebView 里的登录状态）",
        )
        screen.addPreference(
            Preference(context).apply {
                title = "立即签到"
                summary = "使用 Aniyomi WebView 里登录的玖生库账号签到一次"
                setOnPreferenceClickListener {
                    signNow()
                    true
                }
            },
        )
        val statusPreference = Preference(context).apply {
            title = "上次签到结果"
            summary = signStatusPref.ifBlank { "还没有签到记录" }
            setOnPreferenceClickListener {
                val detail = signDetailPref.ifBlank {
                    signStatusPref.ifBlank { "还没有签到记录" }
                }
                AlertDialog.Builder(context)
                    .setTitle("上次签到结果")
                    .setMessage(detail)
                    .setPositiveButton("关闭", null)
                    .show()
                true
            }
        }
        signStatusPreference = statusPreference
        screen.addPreference(statusPreference)
        screen.addPreference(
            Preference(context).apply {
                title = "怎么登录"
                summary = "在扩展页面的 WebView 登录玖生库即可，扩展不保存账号密码"
                setOnPreferenceClickListener {
                    AlertDialog.Builder(context)
                        .setTitle("签到登录")
                        .setMessage(
                            "1. 在扩展页面打开 WebView，登录玖生库\n" +
                                "2. 回到这里点「立即签到」，或等下次刷新列表自动签到\n\n" +
                                "扩展只使用 Aniyomi WebView 的登录态，不会保存账号和密码，也不会绕过网站的付费或隐藏内容。",
                        )
                        .setPositiveButton("知道了", null)
                        .show()
                    true
                }
            },
        )
    }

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

    private fun performSign(): SignResult {
        return synchronized(signLock) {
            val request = Request.Builder()
                .url("$baseUrl/wp-admin/admin-ajax.php")
                .headers(signHeaders)
                .post(
                    FormBody.Builder()
                        .add("action", "user_checkin")
                        .build(),
                )
                .cacheControl(CacheControl.FORCE_NETWORK)
                .build()

            val response = try {
                client.newCall(request).execute()
            } catch (e: Exception) {
                return SignResult(false, e.message ?: "签到请求失败")
            }

            val code = response.code
            val body = response.use { it.body.string() }.trim()

            if (code == 403 &&
                (body.contains("Just a moment", ignoreCase = true) ||
                    body.contains("Attention Required", ignoreCase = true) ||
                    body.contains("cf-mitigated", ignoreCase = true))
            ) {
                return SignResult(false, "被 Cloudflare 拦住，请先在 WebView 打开玖生库完成验证")
            }
            if (code == 400 && body == "0") {
                return SignResult(false, "未登录或登录已过期，请先在 WebView 登录玖生库")
            }
            if (code != 200) {
                val data = runCatching { org.json.JSONObject(body) }.getOrNull()
                val message = data?.optString("msg")?.trim().orEmpty()
                return SignResult(
                    false,
                    message.ifBlank { "签到接口 HTTP $code" },
                )
            }

            val data = runCatching { org.json.JSONObject(body) }.getOrNull()
                ?: return SignResult(false, "签到接口没有返回 JSON，可能站点改版或被 Cloudflare 拦住")
            val isError = when (val value = data.opt("error")) {
                is Boolean -> value
                is Number -> value.toInt() != 0
                is String -> value == "1" || value.equals("true", ignoreCase = true)
                else -> false
            }
            val message = data.optString("msg").trim()

            if (message.contains("请先登录") || message.contains("登录失效")) {
                return SignResult(false, "未登录或登录已过期，请先在 WebView 登录玖生库")
            }
            if (isError) {
                if (message.contains("今日已签到") || message.contains("已经签到")) {
                    return SignResult(true, "今日已签到", "签到接口返回：$message")
                }
                return SignResult(false, message.ifBlank { "签到失败" })
            }
            if (message.isEmpty()) {
                return SignResult(false, "签到接口没有返回结果")
            }
            return SignResult(true, message, "签到接口返回：$message")
        }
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

    private fun hasLoginCookie(): Boolean {
        val raw = runCatching { CookieManager.getInstance().getCookie("$baseUrl/") }
            .getOrNull()
            .orEmpty()
        if (raw.isBlank()) return false
        return raw.split(';').any { cookie ->
            val name = cookie.substringBefore('=').trim()
            name.startsWith("wordpress_logged_in_") &&
                cookie.substringAfter('=', "").isNotBlank()
        }
    }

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

    private suspend fun postsPage(
        page: Int,
        keyword: String,
        board: Int,
        sort: String,
        days: Int,
    ): AnimesPage {
        if (page < 1) return AnimesPage(emptyList(), false)
        val url = postsUrl(page, keyword, board, sort, days)
        val payload = fetchPosts(url)
        return AnimesPage(payload.posts.map(::toAnime), page < payload.totalPages)
    }

    private fun postsUrl(
        page: Int,
        keyword: String,
        board: Int,
        sort: String,
        days: Int,
    ): HttpUrl {
        val builder = "$baseUrl/wp-json/wp/v2/posts".toHttpUrl().newBuilder()
            .addQueryParameter("per_page", PAGE_SIZE.toString())
            .addQueryParameter("page", page.toString())
            .addQueryParameter("order", "desc")
            .addQueryParameter("_fields", "id,date,modified,link,title,categories,content")

        if (keyword.isNotBlank()) {
            builder.addQueryParameter("search", keyword)
            builder.addQueryParameter(
                "orderby",
                when (sort) {
                    "modified" -> "modified"
                    "relevance" -> "relevance"
                    else -> "date"
                },
            )
        } else {
            builder.addQueryParameter("orderby", if (sort == "modified") "modified" else "date")
        }

        if (board != 0) builder.addQueryParameter("categories", board.toString())
        if (days > 0) builder.addQueryParameter("after", afterDate(days))
        return builder.build()
    }

    private suspend fun fetchPosts(url: HttpUrl): PostsPayload {
        val response = client.get(
            url,
            apiHeaders,
            cacheControl = CacheControl.FORCE_NETWORK,
            ensureSuccess = false,
        )
        val code = response.code
        val totalPages = response.header("X-WP-TotalPages")?.toIntOrNull() ?: 0
        val body = response.body.string()
        response.close()

        if (!response.isSuccessful) {
            if (code == 400 && body.contains("rest_post_invalid_page_number")) {
                return PostsPayload(emptyList(), 0)
            }
            val message = runCatching { body.parseAs<WpError>(json).message }.getOrNull()
            throw Exception(
                buildString {
                    append("玖生库：")
                    if (!message.isNullOrBlank()) append(message) else append("HTTP $code")
                    if (message.isNullOrBlank()) append("，接口请求失败。")
                },
            )
        }

        val posts = body.parseAs<List<WpPost>>(json)
        val pages = if (totalPages > 0) totalPages else if (posts.size < PAGE_SIZE) 1 else 9999
        return PostsPayload(posts, pages)
    }

    private fun toAnime(post: WpPost): SAnime {
        val images = contentImages(post.content?.rendered)
        val board = categoryNames(post.categories)
        return SAnime.create().apply {
            url = "/archives/${post.id}"
            title = cleanTitle(post.title?.rendered).ifBlank { "玖生库 #${post.id}" }
            author = "玖生库"
            genre = board.joinToString(" / ").ifBlank { null }
            thumbnail_url = images.firstOrNull() ?: coverProxyUrl(post.id)
            description = buildString {
                append("玖生库")
                post.date?.take(10)?.let { append(" · ").append(it) }
                if (board.isNotEmpty()) append("\n版块：").append(board.joinToString(" / "))
                val text = plainText(post.content?.rendered.orEmpty())
                if (text.isNotBlank()) append("\n\n").append(text.take(SNIPPET_LIMIT))
            }
            status = SAnime.COMPLETED
            update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
            initialized = false
        }
    }

    private fun parseHotPosts(document: Document): List<SAnime> {
        val container = document.selectFirst(".hot-posts") ?: return emptyList()
        val result = ArrayList<SAnime>()
        val seen = HashSet<String>()

        for (item in container.children()) {
            val link = item.selectFirst("a[href*='/archives/']") ?: continue
            val href = link.attr("href")
            val id = ARCHIVE_ID_REGEX.find(href)?.groupValues?.get(1) ?: continue
            if (!seen.add(id)) continue

            val postTitle = item.selectFirst(".term-title a")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: item.selectFirst(".abs-center")?.text()?.trim()
                    ?.replace(READ_COUNT_REGEX, "")
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                ?: link.attr("title").trim().takeIf { it.isNotEmpty() }
                ?: "玖生库 #$id"
            val thumbnail = item.selectFirst("img[data-src]")?.attr("data-src")
                ?.takeIf { it.isNotBlank() }
                ?: item.selectFirst("img[src]")?.attr("src")?.takeIf { it.isNotBlank() }

            result.add(
                SAnime.create().apply {
                    url = "/archives/$id"
                    this.title = cleanTitle(postTitle)
                    author = "玖生库"
                    genre = "热门"
                    thumbnail_url = absoluteUrl(thumbnail) ?: coverProxyUrl(id.toInt())
                    description = "玖生库 · 首页阅读榜"
                    status = SAnime.COMPLETED
                    update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
                    initialized = false
                },
            )
        }
        return result
    }

    // ============================== 详情 / 剧集 ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val id = ARCHIVE_ID_REGEX.find(anime.url)?.groupValues?.get(1)
            ?: throw Exception("玖生库：无法识别帖子地址，请刷新列表后重试。")
        val response = client.get(
            "$baseUrl/wp-json/wp/v2/posts/$id",
            apiHeaders,
            cacheControl = CacheControl.FORCE_NETWORK,
            ensureSuccess = false,
        )
        val code = response.code
        val body = response.body.string()
        response.close()
        if (!response.isSuccessful) {
            if (code == 404) throw Exception("玖生库：帖子不存在或已被删除。")
            throw Exception("玖生库：HTTP $code，帖子详情加载失败。")
        }

        val post = body.parseAs<WpPost>(json)
        val content = post.content?.rendered.orEmpty()
        val images = contentImages(content)
        val videos = videoUrls(content)
        val media = LinkedHashMap<String, String>()
        images.forEachIndexed { index, url -> media.putIfAbsent(url, "预览图 ${index + 1}") }
        videos.forEachIndexed { index, url -> media.putIfAbsent(url, "视频 ${index + 1}") }
        val board = categoryNames(post.categories)

        val newAnime = if (fetchDetails) {
            val text = plainText(content)
            SAnime.create().apply {
                url = "/archives/${post.id}"
                title = cleanTitle(post.title?.rendered).ifBlank { "玖生库 #${post.id}" }
                author = "玖生库"
                genre = board.joinToString(" / ").ifBlank { null }
                thumbnail_url = images.firstOrNull() ?: anime.thumbnail_url ?: coverProxyUrl(post.id)
                description = buildString {
                    append("版块：").append(board.joinToString(" / ").ifBlank { "未分类" })
                    post.date?.let { append('\n').append("发布：").append(it.replace('T', ' ')) }
                    if (text.isNotBlank()) {
                        append("\n\n").append(text.take(DESCRIPTION_LIMIT))
                    } else {
                        append("\n\n（正文为空，可能只有附件或下载链接。）")
                    }
                    append("\n\n原帖：").append(baseUrl).append("/archives/${post.id}")
                    append("\n（预览图 / 视频已列在剧集；网盘、附件和「付费后查看」等隐藏内容请在 WebView 登录并按站点要求查看，扩展不绕过限制。）")
                }
                status = SAnime.COMPLETED
                update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
            }
        } else {
            anime
        }

        val newEpisodes = if (fetchEpisodes) {
            media.map { (url, name) ->
                SEpisode.create().apply {
                    this.url = url
                    this.name = name
                    episode_number = (media.keys.indexOf(url) + 1).toFloat()
                    scanlator = NAME
                }
            }
        } else {
            episodes
        }

        return SAnimeUpdate(newAnime, newEpisodes)
    }

    // ============================== 播放 ==============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        if (episode.url.isBlank()) return emptyList()
        return listOf(Hoster(hosterUrl = episode.url, hosterName = NAME))
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        if (url.isBlank()) return emptyList()
        return listOf(
            Video(
                videoUrl = url,
                videoTitle = mediaName(url, 1),
                headers = mediaHeaders(url),
            ),
        )
    }

    // ============================== 封面 ==============================

    private fun coverProxyUrl(postId: Int): String? =
        runCatching { imageServer.urlFor("$baseUrl/archives/$postId") }.getOrNull()

    /** 文章页 → 头图（没有时再取正文首图）→ 图片字节。 */
    private fun coverBytes(apiBytes: ByteArray): ByteArray? {
        val document = Jsoup.parse(String(apiBytes, Charsets.UTF_8), baseUrl)
        val imageUrl = headCoverImage(document) ?: return null
        return fetchImageBytes(imageUrl)
    }

    private fun headCoverImage(document: Document): String? {
        coverImageUrl(document.selectFirst(".single-head-cover img"))?.let { return it }
        val content = document.selectFirst(".article-content, .wp-posts-content") ?: return null
        for (image in content.select("img")) {
            coverImageUrl(image)?.let { return it }
        }
        return null
    }

    private fun coverImageUrl(image: Element?): String? {
        if (image == null) return null
        val raw = image.attr("data-src").trim()
            .ifBlank { image.attr("data-original").trim() }
            .ifBlank { image.attr("src").trim() }
        if (raw.isBlank() || isPlaceholderImage(raw)) return null
        return absoluteUrl(raw)?.takeIf { !isPlaceholderImage(it) }
    }

    private fun isPlaceholderImage(url: String): Boolean =
        url.contains("thumbnail-lg.svg", ignoreCase = true) ||
            url.contains("thumbnail.svg", ignoreCase = true) ||
            url.contains("/themes/zibll/img/thumbnail", ignoreCase = true)

    private fun fetchImageBytes(url: String): ByteArray? = runCatching {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", webViewUserAgent)
            .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
            .header("Referer", "$baseUrl/")
        if (url.contains("jiushengku.com", ignoreCase = true)) {
            val cookie = runCatching { CookieManager.getInstance().getCookie(url) }
                .getOrNull()
                .orEmpty()
            if (cookie.isNotBlank()) builder.header("Cookie", cookie)
        }
        imageClient.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) return@use null
            response.body.bytes().takeIf(::looksLikeImage)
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

    // ============================== 网络 ==============================

    private suspend fun getDocument(url: String): Document {
        val response = client.get(
            url,
            headers,
            cacheControl = CacheControl.FORCE_NETWORK,
            ensureSuccess = false,
        )
        return response.use { res ->
            if (!res.isSuccessful) throw Exception("玖生库：HTTP ${res.code}")
            val document = res.asJsoup()
            val title = document.title()
            if (title.contains("Just a moment", ignoreCase = true) ||
                title.contains("Attention Required", ignoreCase = true)
            ) {
                throw Exception("玖生库：被 Cloudflare 拦住，请先在 Aniyomi 的 WebView 打开站点完成验证。")
            }
            document
        }
    }

    // ============================== 解析工具 ==============================

    private fun contentImages(content: String?): List<String> {
        if (content.isNullOrBlank()) return emptyList()
        val document = Jsoup.parse(content, baseUrl)
        return document.select("img").mapNotNull { image ->
            val src = image.attr("src")
            val raw = if (src.isBlank() || src.startsWith("data:", ignoreCase = true)) {
                image.attr("data-src").ifBlank { image.attr("data-full-url") }
            } else {
                src
            }
            absoluteUrl(raw)?.takeIf { !isPlaceholderImage(it) }
        }.distinct()
    }

    private fun videoUrls(content: String): List<String> {
        val document = Jsoup.parse(content, baseUrl)
        val videos = LinkedHashSet<String>()
        for (video in document.select("video[src], video source[src]")) {
            absoluteUrl(video.attr("src"))?.let(videos::add)
        }
        for (link in document.select("a[href]")) {
            val url = absoluteUrl(link.attr("href")) ?: continue
            if (VIDEO_REGEX.containsMatchIn(url)) videos.add(url)
        }
        return videos.toList()
    }

    private fun absoluteUrl(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.startsWith("data:", ignoreCase = true) ||
            value.startsWith("javascript:", ignoreCase = true)
        ) {
            return null
        }
        return when {
            value.startsWith("//") -> "https:$value"
            value.startsWith("https://", ignoreCase = true) ||
                value.startsWith("http://", ignoreCase = true) -> value
            value.startsWith("/") -> baseUrl + value
            else -> "$baseUrl/$value"
        }
    }

    private fun mediaName(url: String, index: Int): String {
        val ext = url.substringBefore('?').substringAfterLast('.', "").lowercase()
        return when {
            ext == "gif" -> "动图 $index"
            ext in VIDEO_EXTENSIONS -> "视频 $index"
            else -> "图片 $index"
        }
    }

    private fun mediaHeaders(url: String): Headers {
        if (!url.contains("jiushengku.com", ignoreCase = true)) return headers
        return headers
    }

    private fun categoryNames(ids: List<Int>): List<String> =
        ids.mapNotNull { CATEGORY_NAMES[it] }.distinct()

    private fun cleanTitle(value: String?): String {
        val text = value.orEmpty()
        return runCatching { Jsoup.parse(text).text() }.getOrDefault(text).trim()
    }

    private fun plainText(html: String): String {
        val text = runCatching {
            Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY).toString()
        }.getOrDefault(html)
        return text
            .replace('\u00A0', ' ')
            .lines()
            .joinToString("\n") { it.trim() }
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()
    }

    private fun boardOf(filters: AnimeFilterList): Int {
        val state = filters.filterIsInstance<BoardFilter>().firstOrNull()?.state ?: 0
        return BOARD_IDS.getOrNull(state) ?: 0
    }

    private fun sortOf(filters: AnimeFilterList): String {
        val state = filters.filterIsInstance<SortFilter>().firstOrNull()?.state ?: 0
        return SORT_VALUES.getOrNull(state) ?: "date"
    }

    private fun timeOf(filters: AnimeFilterList): Int {
        val state = filters.filterIsInstance<TimeFilter>().firstOrNull()?.state ?: 0
        return TIME_DAYS.getOrNull(state) ?: 0
    }

    private fun afterDate(days: Int): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
        format.timeZone = TimeZone.getTimeZone("Asia/Shanghai")
        return format.format(Date(System.currentTimeMillis() - days * 24L * 60 * 60 * 1000))
    }

    private data class PostsPayload(
        val posts: List<WpPost>,
        val totalPages: Int,
    )

    private data class SignResult(
        val success: Boolean,
        val message: String,
        val detail: String = "",
    )

    private class BoardFilter : AnimeFilter.Select<String>("版块", BOARD_NAMES)

    private class SortFilter : AnimeFilter.Select<String>("排序", SORT_NAMES)

    private class TimeFilter : AnimeFilter.Select<String>("时间", TIME_NAMES)

    companion object {
        private const val NAME = "玖生库"
        private const val FALLBACK_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val PAGE_SIZE = 20
        private const val DESCRIPTION_LIMIT = 3500
        private const val SNIPPET_LIMIT = 500
        private const val PREF_AUTO_SIGN = "auto_sign"
        private const val PREF_LAST_SIGN = "last_sign_day"
        private const val PREF_SIGN_STATUS = "sign_status"
        private const val PREF_SIGN_DETAIL = "sign_detail"
        private const val COVER_PORT = 18950
        private const val IMAGE_TIMEOUT_SECONDS = 45L
        private val VIDEO_REGEX = Regex("""\.(?:mp4|webm|mov|m4v|m3u8)(?:[?#].*)?$""", RegexOption.IGNORE_CASE)
        private val VIDEO_EXTENSIONS = setOf("mp4", "webm", "mov", "m4v", "m3u8")
        private val ARCHIVE_ID_REGEX = Regex("""/archives/(\d+)""")
        private val READ_COUNT_REGEX = Regex("""\d+(?:\.\d+)?[WwMmKk]?\+?人已阅读""")

        private val BOARD_NAMES = arrayOf(
            "全部版块",
            "KK KKS 全部",
            "人物卡作者",
            "场景卡作者",
            "散卡（百度网盘）",
            "场景杂卡",
            "服装杂卡",
            "热门杂卡",
            "未分类杂卡",
            "KK插件|游戏|教程",
            "PC其他游戏 全部",
            "HS2|AI少女",
            "VAM",
            "其他游戏",
            "游戏MOD 全部",
            "原神美化",
            "星铁美化",
            "绝区零美化",
            "鸣潮美化",
            "MOD教程和启动器",
            "终末地美化",
            "软件资源 全部",
            "安卓软件",
            "入站必读",
        )
        private val BOARD_IDS = intArrayOf(
            0, 1, 5, 6, 9, 10, 11, 12, 13, 47,
            49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 61, 63, 64, 14,
        )

        private val SORT_NAMES = arrayOf("最新发布", "最近更新", "相关度")
        private val SORT_VALUES = arrayOf("date", "modified", "relevance")
        private val TIME_NAMES = arrayOf("不限时间", "1周内", "1个月内", "3个月内", "1年内")
        private val TIME_DAYS = intArrayOf(0, 7, 30, 90, 365)

        private val CATEGORY_NAMES = mapOf(
            1 to "KK KKS",
            5 to "人物卡作者",
            6 to "场景卡作者",
            9 to "散卡",
            10 to "场景杂卡",
            11 to "服装杂卡",
            12 to "热门杂卡",
            13 to "未分类杂卡",
            14 to "入站必读",
            47 to "KK插件|游戏|教程",
            49 to "PC其他游戏",
            50 to "HS2|AI少女",
            51 to "VAM",
            52 to "其他游戏",
            53 to "游戏MOD",
            54 to "原神美化",
            55 to "星铁美化",
            56 to "绝区零美化",
            57 to "鸣潮美化",
            58 to "MOD教程和启动器",
            61 to "终末地美化",
            63 to "软件资源",
            64 to "安卓软件",
        )
    }
}
