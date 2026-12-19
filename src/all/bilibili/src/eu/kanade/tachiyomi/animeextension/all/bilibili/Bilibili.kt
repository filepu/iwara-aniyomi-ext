package eu.kanade.tachiyomi.animeextension.all.bilibili

import android.app.AlertDialog
import android.text.InputType
import android.widget.Toast
import android.webkit.CookieManager
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Hoster.Companion.toHosterList
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addEditTextPreference
import keiyoushi.utils.addListPreference
import keiyoushi.utils.delegate
import keiyoushi.utils.getPreferencesLazy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * 哔哩哔哩视频源。
 *
 * 「最近更新」不是全站最新，而是登录账号关注 UP 主的视频动态：
 *  - 动态 feed 需要 WBI 签名和登录 Cookie（至少 SESSDATA）。
 *  - 优先读取 AniYomi WebView 里的 B站登录态，也可以在扩展设置手动填 Cookie。
 *  - WebView 打开的是正常视频页，不是 API 地址。
 *  - 只读浏览；播放使用 B站 playurl 返回的 MP4 直链。
 */
@Source
class Bilibili(
    override val lang: String,
    override val id: Long,
) : AniSource(), ConfigurableAnimeSource {

    override val name = "哔哩哔哩"
    override val baseUrl = "https://www.bilibili.com"
    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private val cookiePref by preferences.delegate(PREF_COOKIE, "")
    private val qualityPref by preferences.delegate(PREF_QUALITY, "auto")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 动态接口是游标翻页；按 Aniyomi 的页码保存下一游标。 */
    private val feedOffsets = mutableMapOf<Int, String>()
    private val feedLock = Any()

    @Volatile
    private var sessionReady = false

    @Volatile
    private var wbiCache: WbiCache? = null

    private class WbiCache(val mixinKey: String, val fetchedAt: Long)

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder =
        rateLimit(2, 1.seconds, 500.milliseconds) { it.host == "api.bilibili.com" }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("Referer", "$baseUrl/")

    // ============================== 列表 ==============================

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val data = apiData(
            path = "/x/web-interface/popular",
            params = mapOf(
                "ps" to POPULAR_PAGE_SIZE.toString(),
                "pn" to page.toString(),
            ),
        )
        val list = data.optJSONArray("list") ?: return AnimesPage(emptyList(), false)
        val animes = ArrayList<SAnime>(list.length())
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val bvid = item.optString("bvid", "")
            if (bvid.isBlank()) continue
            val owner = item.optJSONObject("owner")
            val stat = item.optJSONObject("stat")
            val duration = item.optInt("duration", 0)
            val extra = buildList {
                if (duration > 0) add(formatDuration(duration))
                stat?.let {
                    add("播放 ${formatCount(it.optLong("view", 0L))}")
                    add("弹幕 ${formatCount(it.optLong("danmaku", 0L))}")
                }
            }.joinToString(" · ")

            animes.add(
                SAnime.create().apply {
                    url = "/video/$bvid"
                    title = item.optString("title", "").ifBlank { "视频 $bvid" }
                    thumbnail_url = httpsUrl(item.optString("pic", ""))
                    author = owner?.optString("name", "").orEmpty()
                    genre = item.optString("tname", "").ifBlank { null }
                    description = briefDescription(
                        author = author.orEmpty(),
                        pubTs = item.optLong("pubdate", 0L),
                        extra = extra,
                    )
                    status = SAnime.COMPLETED
                    update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
                    initialized = false
                },
            )
        }
        return AnimesPage(animes, animes.size >= POPULAR_PAGE_SIZE)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        if (page <= 1) {
            synchronized(feedLock) { feedOffsets.clear() }
        }
        if (!hasLoginCookie()) throw Exception(LOGIN_MESSAGE)

        val offset = if (page <= 1) {
            ""
        } else {
            synchronized(feedLock) { feedOffsets[page] }
                ?: throw Exception("关注动态翻页游标已失效，请回到第一页重新刷新。")
        }

        val params = linkedMapOf(
            "timezone_offset" to "-480",
            "type" to "video",
            "offset" to offset,
        )
        val data = apiData(
            path = "/x/polymer/web-dynamic/v1/feed/all",
            params = params,
            signed = true,
            requireLogin = true,
        )
        val items = data.optJSONArray("items") ?: JSONArray()
        val animes = parseDynamicItems(items)
        val nextOffset = data.optString("offset", "")
        if (nextOffset.isNotBlank()) {
            synchronized(feedLock) { feedOffsets[page + 1] = nextOffset }
        }
        return AnimesPage(animes, data.optBoolean("has_more", false))
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val keyword = query.trim()
        if (keyword.isEmpty()) return getPopularAnime(page)

        val order = ORDER_VALUES.getOrElse(
            (filters.getOrNull(0) as? AnimeFilter.Select<*>)?.state ?: 0,
        ) { "totalrank" }
        val duration = DURATION_VALUES.getOrElse(
            (filters.getOrNull(1) as? AnimeFilter.Select<*>)?.state ?: 0,
        ) { "" }

        val params = linkedMapOf(
            "search_type" to "video",
            "keyword" to keyword,
            "page" to page.toString(),
            "page_size" to SEARCH_PAGE_SIZE.toString(),
            "order" to order,
        )
        if (duration.isNotBlank()) params["duration"] = duration

        val data = apiData(
            path = "/x/web-interface/search/type",
            params = params,
        )
        val results = data.optJSONArray("result") ?: return AnimesPage(emptyList(), false)
        val animes = ArrayList<SAnime>(results.length())
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val bvid = item.optString("bvid", "")
            if (bvid.isBlank()) continue
            val title = Jsoup.parse(item.optString("title", "")).text()
                .ifBlank { "视频 $bvid" }
            val extra = buildList {
                add("播放 ${formatCount(item.optLong("play", 0L))}")
                add("弹幕 ${formatCount(item.optLong("video_review", 0L))}")
            }.joinToString(" · ")

            animes.add(
                SAnime.create().apply {
                    url = "/video/$bvid"
                    this.title = title
                    thumbnail_url = httpsUrl(item.optString("pic", ""))
                    author = item.optString("author", "")
                    genre = item.optString("typename", "").ifBlank { null }
                    description = briefDescription(
                        author = author.orEmpty(),
                        pubTs = item.optLong("pubdate", 0L),
                        extra = extra,
                    )
                    status = SAnime.COMPLETED
                    update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
                    initialized = false
                },
            )
        }
        val hasNext = data.optInt("numPages", 0) > page
        return AnimesPage(animes, hasNext)
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        SearchOrderFilter(),
        SearchDurationFilter(),
    )

    private class SearchOrderFilter : AnimeFilter.Select<String>("排序", ORDER_NAMES)

    private class SearchDurationFilter : AnimeFilter.Select<String>("时长", DURATION_NAMES)

    private fun parseDynamicItems(items: JSONArray): List<SAnime> {
        val result = LinkedHashMap<String, SAnime>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            if (item.optString("type", "") != "DYNAMIC_TYPE_AV") continue
            val modules = item.optJSONObject("modules") ?: continue
            val major = modules.optJSONObject("module_dynamic")
                ?.optJSONObject("major")
                ?: continue
            if (major.optString("type", "") != "MAJOR_TYPE_ARCHIVE") continue
            val archive = major.optJSONObject("archive") ?: continue
            val bvid = archive.optString("bvid", "")
            if (bvid.isBlank()) continue

            val authorObj = modules.optJSONObject("module_author")
            val authorName = authorObj?.optString("name", "").orEmpty()
            val pubTs = authorObj?.optLong("pub_ts", 0L) ?: 0L
            val stat = archive.optJSONObject("stat")
            val extra = buildList {
                archive.optString("duration_text", "").takeIf { it.isNotBlank() }?.let { add(it) }
                stat?.optString("play", "")?.takeIf { it.isNotBlank() }?.let { add("播放 $it") }
                stat?.optString("danmaku", "")?.takeIf { it.isNotBlank() }?.let { add("弹幕 $it") }
            }.joinToString(" · ")

            if (bvid !in result) {
                result[bvid] = SAnime.create().apply {
                    url = "/video/$bvid"
                    title = archive.optString("title", "").ifBlank { "视频 $bvid" }
                    thumbnail_url = httpsUrl(archive.optString("cover", ""))
                    author = authorName
                    description = briefDescription(authorName, pubTs, extra)
                    status = SAnime.COMPLETED
                    update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
                    initialized = false
                }
            }
        }
        return result.values.toList()
    }

    // ============================== 详情 / 剧集 ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val bvid = bvidOf(anime.url) ?: throw Exception("B站：无效的视频地址")
        val data = viewData(bvid)
        val newAnime = if (fetchDetails) parseAnime(data, bvid) else anime
        val newEpisodes = if (fetchEpisodes) parseEpisodes(data, bvid) else episodes
        return SAnimeUpdate(newAnime, newEpisodes)
    }

    private suspend fun viewData(bvid: String): JSONObject =
        apiData(
            path = "/x/web-interface/view",
            params = mapOf("bvid" to bvid),
        )

    private fun parseAnime(data: JSONObject, bvid: String): SAnime {
        val owner = data.optJSONObject("owner")
        val author = owner?.optString("name", "").orEmpty()
        return SAnime.create().apply {
            url = "/video/$bvid"
            title = data.optString("title", "").ifBlank { "视频 $bvid" }
            thumbnail_url = httpsUrl(data.optString("pic", ""))
            this.author = author
            status = SAnime.COMPLETED
            genre = data.optString("tname_v2", "")
                .ifBlank { data.optString("tname", "") }
                .ifBlank { null }
            description = fullDescription(data, bvid)
            update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
            initialized = true
        }
    }

    private fun parseEpisodes(data: JSONObject, bvid: String): List<SEpisode> {
        val pages = data.optJSONArray("pages")
        val pubTs = data.optLong("pubdate", 0L) * 1000L
        val owner = data.optJSONObject("owner")?.optString("name", "").orEmpty()
        val episodes = ArrayList<SEpisode>()

        if (pages != null && pages.length() > 0) {
            for (i in 0 until pages.length()) {
                val page = pages.optJSONObject(i) ?: continue
                val pageNo = page.optInt("page", i + 1).coerceAtLeast(1)
                val part = page.optString("part", "")
                    .ifBlank { data.optString("title", "") }
                    .ifBlank { "P$pageNo" }
                episodes.add(
                    SEpisode.create().apply {
                        url = "/video/$bvid?p=$pageNo"
                        name = part
                        episode_number = pageNo.toFloat()
                        date_upload = pubTs
                        scanlator = owner.ifBlank { null }
                    },
                )
            }
        } else {
            episodes.add(
                SEpisode.create().apply {
                    url = "/video/$bvid"
                    name = data.optString("title", "").ifBlank { "正片" }
                    episode_number = 1f
                    date_upload = pubTs
                    scanlator = owner.ifBlank { null }
                },
            )
        }
        return episodes
    }

    // ============================== 播放 ==============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val videos = fetchVideos(episode)
        if (videos.isEmpty()) throw Exception("B站：这个视频没有拿到可播放的地址")
        return videos.toHosterList()
    }

    private suspend fun fetchVideos(episode: SEpisode): List<Video> {
        val bvid = bvidOf(episode.url) ?: throw Exception("B站：无效的视频地址")
        val pageNo = Regex("""[?&]p=(\d+)""").find(episode.url)?.groupValues?.get(1)?.toIntOrNull() ?: 1
        val data = viewData(bvid)

        var cid = data.optLong("cid", 0L)
        val pages = data.optJSONArray("pages")
        if (pages != null && pages.length() > 0) {
            var found = 0L
            for (i in 0 until pages.length()) {
                val page = pages.optJSONObject(i) ?: continue
                if (page.optInt("page", i + 1) == pageNo) {
                    found = page.optLong("cid", 0L)
                    break
                }
            }
            if (found <= 0L) found = pages.optJSONObject(0)?.optLong("cid", 0L) ?: 0L
            cid = found
        }
        if (cid <= 0L) throw Exception("B站：找不到这个视频的 CID")

        val qn = qualityQn()
        val play = apiData(
            path = "/x/player/playurl",
            params = mapOf(
                "bvid" to bvid,
                "cid" to cid.toString(),
                "qn" to qn,
                "fnval" to "1",
                "fnver" to "0",
                "fourk" to "0",
                "platform" to "html5",
                "high_quality" to "1",
            ),
        )

        val durls = play.optJSONArray("durl")
            ?: throw Exception("B站：没有返回 MP4 播放地址（该视频可能不支持网页播放）")
        val quality = play.optInt("quality", qn.toIntOrNull() ?: 64)
        val label = qualityLabel(quality)
        val streamHeaders = headers.newBuilder()
            .set("Referer", "$baseUrl/")
            .build()

        val videos = ArrayList<Video>()
        for (i in 0 until durls.length()) {
            val durl = durls.optJSONObject(i) ?: continue
            val url = httpsUrl(durl.optString("url", ""))
            if (url.isBlank()) continue
            val title = if (durls.length() > 1) {
                "$label · 分段 ${i + 1}/${durls.length()}"
            } else {
                label
            }
            videos.add(
                Video(
                    videoUrl = url,
                    videoTitle = title,
                    resolution = resolutionOf(quality),
                    headers = streamHeaders,
                ),
            )
        }
        return videos
    }

    private fun qualityQn(): String = when (qualityPref) {
        "auto" -> "80"
        else -> qualityPref
    }

    private fun qualityLabel(qn: Int): String = when (qn) {
        127 -> "8K"
        126 -> "杜比视界"
        125 -> "HDR"
        120 -> "4K"
        116 -> "1080P60"
        112 -> "1080P+"
        80 -> "1080P"
        74 -> "720P60"
        64 -> "720P"
        32 -> "480P"
        16 -> "360P"
        else -> "视频"
    }

    private fun resolutionOf(qn: Int): Int? = when (qn) {
        127, 126, 125, 120 -> 2160
        116, 112, 80 -> 1080
        74, 64 -> 720
        32 -> 480
        16 -> 360
        else -> null
    }

    // ============================== 接口 / 登录 ==============================

    /**
     * 动态接口必须带 WBI 签名；其密钥来自 nav 接口（即使未登录，data.wbi_img 也会返回）。
     * 签名算法和密钥缓存都在这里，普通搜索/详情/播放接口不需要签名。
     */
    private suspend fun apiData(
        path: String,
        params: Map<String, String> = emptyMap(),
        signed: Boolean = false,
        requireLogin: Boolean = false,
    ): JSONObject {
        if (requireLogin && !hasLoginCookie()) throw Exception(LOGIN_MESSAGE)

        var refreshedWbi = false
        while (true) {
            val url = if (signed) {
                signedApiUrl(path, params, forceRefresh = refreshedWbi)
            } else {
                unsignedApiUrl(path, params)
            }
            val root = rawJson(url)
            val code = root.optInt("code", 0)
            if (code == 0) return root.optJSONObject("data") ?: JSONObject()
            if (code == -101) throw Exception(LOGIN_MESSAGE)
            if (signed && !refreshedWbi && (code == -352 || code == -403)) {
                refreshedWbi = true
                wbiCache = null
                continue
            }
            throw apiError(code, root.optString("message", ""))
        }
    }

    private suspend fun rawJson(url: String): JSONObject {
        prepareSession()
        val response = try {
            client.get(
                url = url,
                headers = cookieHeaders(url),
                cacheControl = CacheControl.FORCE_NETWORK,
                ensureSuccess = false,
            )
        } catch (e: Exception) {
            throw Exception("B站请求失败：${e.message ?: "网络错误"}")
        }
        response.use {
            if (!it.isSuccessful) {
                when (it.code) {
                    412 -> throw Exception("B站接口被风控拦截（HTTP 412），请稍后再试，或重新在 WebView 登录。")
                    429 -> throw Exception("B站请求太频繁（HTTP 429），稍后再试。")
                    else -> throw Exception("B站接口 HTTP ${it.code}")
                }
            }
            val body = it.body.string()
            return try {
                JSONObject(body)
            } catch (_: Exception) {
                throw Exception("B站接口返回了无法解析的内容")
            }
        }
    }

    private suspend fun prepareSession() {
        if (sessionReady) return
        if (!hasCookie("buvid3")) {
            runCatching {
                client.get(
                    url = baseUrl,
                    headers = cookieHeaders(baseUrl, includeOrigin = false),
                    cacheControl = CacheControl.FORCE_NETWORK,
                ).close()
            }
        }
        sessionReady = true
    }

    private fun unsignedApiUrl(path: String, params: Map<String, String>): String {
        val builder = "$API_BASE$path".toHttpUrl().newBuilder()
        params.forEach { (key, value) -> builder.addQueryParameter(key, value) }
        return builder.build().toString()
    }

    private suspend fun signedApiUrl(
        path: String,
        params: Map<String, String>,
        forceRefresh: Boolean,
    ): String {
        val mixinKey = wbiMixinKey(forceRefresh)
        return "$API_BASE$path?${wbiQuery(params, mixinKey)}"
    }

    private suspend fun wbiMixinKey(forceRefresh: Boolean): String {
        val now = System.currentTimeMillis()
        val cached = wbiCache
        if (!forceRefresh && cached != null && now - cached.fetchedAt < WBI_TTL_MS) {
            return cached.mixinKey
        }
        val root = rawJson("$API_BASE/x/web-interface/nav")
        val wbi = root.optJSONObject("data")?.optJSONObject("wbi_img")
        val img = wbi?.optString("img_url", "").orEmpty()
            .substringAfterLast('/')
            .substringBefore('.')
        val sub = wbi?.optString("sub_url", "").orEmpty()
            .substringAfterLast('/')
            .substringBefore('.')
        if (img.isBlank() || sub.isBlank()) {
            throw Exception("B站接口：没有拿到 WBI 签名密钥，请稍后再试。")
        }
        val raw = img + sub
        if (raw.length < MIXIN_KEY_ENC_TAB.size) {
            throw Exception("B站接口：WBI 密钥格式异常，请稍后再试。")
        }
        val mixinKey = buildString {
            MIXIN_KEY_ENC_TAB.forEach { append(raw[it]) }
        }
        wbiCache = WbiCache(mixinKey, now)
        return mixinKey
    }

    private fun wbiQuery(params: Map<String, String>, mixinKey: String): String {
        val signed = params.toMutableMap()
        signed["wts"] = (System.currentTimeMillis() / 1000L).toString()
        val query = signed.toSortedMap().entries.joinToString("&") { (key, value) ->
            "${encodeWbi(key)}=${encodeWbi(value.replace(WBI_FILTER_REGEX, ""))}"
        }
        return "$query&w_rid=${md5Hex(query + mixinKey)}"
    }

    private fun encodeWbi(value: String): String =
        URLEncoder.encode(value, "UTF-8")
            .replace("+", "%20")
            .replace("*", "%2A")
            .replace("%7E", "~")

    private fun md5Hex(value: String): String =
        MessageDigest.getInstance("MD5")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private fun apiError(code: Int, message: String): Exception {
        val suffix = if (message.isBlank()) "" else "：$message"
        return when (code) {
            -101 -> Exception(LOGIN_MESSAGE)
            -352, -412, -403 -> Exception("B站接口触发风控（$code）：稍后再试；一直失败请重新在 WebView 登录或更新 Cookie。")
            -404 -> Exception("B站内容不存在或已下架")
            -400 -> Exception("B站请求参数错误$suffix")
            else -> Exception("B站接口错误 $code$suffix")
        }
    }

    private fun cookieHeaders(url: String, includeOrigin: Boolean = true): Headers {
        val builder = headers.newBuilder()
        if (includeOrigin) builder.set("Origin", baseUrl)
        val cookie = mergedCookies(url)
        if (cookie.isNotBlank()) builder.set("Cookie", cookie)
        return builder.build()
    }

    /**
     * 合并 OkHttp 的 CookieJar、AniYomi WebView 的 CookieManager 和设置里手填的 Cookie。
     * 手填的优先级最高；WebView 登录态通常不需要手填。
     */
    private fun mergedCookies(url: String): String {
        val cookies = LinkedHashMap<String, String>()
        url.toHttpUrlOrNull()?.let { httpUrl ->
            runCatching { client.cookieJar.loadForRequest(httpUrl) }
                .getOrNull()
                ?.forEach { cookies[it.name] = it.value }
        }
        automaticCookies().forEach { (name, value) -> cookies[name] = value }
        parseCookieString(manualCookie()).forEach { (name, value) -> cookies[name] = value }
        return cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun automaticCookies(): Map<String, String> {
        val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (url in listOf("$baseUrl/", "$API_BASE/")) {
            val raw = runCatching { manager.getCookie(url) }.getOrNull() ?: continue
            parseCookieString(raw).forEach { (name, value) -> result[name] = value }
        }
        return result
    }

    private fun manualCookie(): String {
        val raw = cookiePref.trim()
        if (raw.isEmpty()) return ""
        val withoutPrefix = if (raw.startsWith("cookie:", ignoreCase = true)) {
            raw.substringAfter(':').trim()
        } else {
            raw
        }
        return withoutPrefix.replace(Regex("""[\r\n]+"""), " ").trim()
    }

    private fun parseCookieString(raw: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        if (raw.isBlank()) return result
        raw.split(';').forEach { part ->
            val index = part.indexOf('=')
            if (index <= 0) return@forEach
            val name = part.substring(0, index).trim()
            val value = part.substring(index + 1).trim()
            if (name.isNotEmpty() && value.isNotEmpty()) result[name] = value
        }
        return result
    }

    private fun hasCookie(name: String): Boolean =
        parseCookieString(mergedCookies("$API_BASE/")).containsKey(name)

    private fun hasLoginCookie(): Boolean = hasCookie("SESSDATA")

    private suspend fun loginStatus(): String {
        val root = rawJson("$API_BASE/x/web-interface/nav")
        val data = root.optJSONObject("data")
        return if (data?.optBoolean("isLogin", false) == true) {
            val name = data.optString("uname", "").ifBlank { "已登录" }
            "已登录：$name（UID ${data.optLong("mid", 0L)}）"
        } else {
            "未登录：WebView 里没有 B站登录态，Cookie 里也没有有效 SESSDATA"
        }
    }

    // ============================== 设置 ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val context = screen.context
        screen.addEditTextPreference(
            key = PREF_COOKIE,
            default = "",
            title = "Cookie（可选）",
            summary = "一般留空：先在扩展的 WebView 登录 B站即可自动读取",
            dialogMessage = "只有 WebView 自动读取失败时才填。Cookie 必须包含 SESSDATA；只保存在本机，不要发给别人。",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
        )
        screen.addListPreference(
            key = PREF_QUALITY,
            default = "auto",
            title = "播放清晰度",
            summary = "自动会尽量取最高可用；未登录一般最高 720P",
            entries = QUALITY_NAMES,
            entryValues = QUALITY_VALUES,
        )
        screen.addPreference(
            Preference(context).apply {
                title = "检查登录状态"
                summary = "点一下确认 WebView / Cookie 是否已登录 B站"
                setOnPreferenceClickListener {
                    val pref = this
                    pref.summary = "正在检查…"
                    scope.launch {
                        val message = runCatching { loginStatus() }
                            .getOrElse { it.message ?: "检查失败" }
                        withContext(Dispatchers.Main) {
                            pref.summary = message
                            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                        }
                    }
                    true
                }
            },
        )
        screen.addPreference(
            Preference(context).apply {
                title = "怎么登录"
                summary = "「最近更新」读取关注 UP 主的视频动态"
                setOnPreferenceClickListener {
                    AlertDialog.Builder(context)
                        .setTitle("关注动态登录")
                        .setMessage(
                            "1. 在扩展页面打开 WebView，登录 bilibili.com\n" +
                                "2. 回到这里点「检查登录状态」\n" +
                                "3. 如果仍提示未登录，把包含 SESSDATA 的 Cookie 填到上一项\n\n" +
                                "这个源只读关注动态和视频信息，不会点赞、评论或投稿。",
                        )
                        .setPositiveButton("知道了", null)
                        .show()
                    true
                }
            },
        )
    }

    // ============================== 工具 ==============================

    private fun briefDescription(author: String, pubTs: Long, extra: String): String {
        val parts = ArrayList<String>(3)
        if (author.isNotBlank()) parts.add("UP主：$author")
        if (pubTs > 0L) parts.add(formatDate(pubTs))
        if (extra.isNotBlank()) parts.add(extra)
        return parts.joinToString(" · ")
    }

    private fun fullDescription(data: JSONObject, bvid: String): String {
        val sb = StringBuilder()
        val desc = data.optString("desc", "").trim()
        if (desc.isNotEmpty()) sb.append(desc).append("\n\n")

        data.optJSONObject("owner")?.optString("name", "")?.takeIf { it.isNotBlank() }?.let {
            sb.append("UP主：").append(it).append("\n")
        }
        val pubTs = data.optLong("pubdate", 0L)
        if (pubTs > 0L) sb.append("发布：").append(formatDate(pubTs)).append("\n")
        val duration = data.optInt("duration", 0)
        if (duration > 0) sb.append("时长：").append(formatDuration(duration)).append("\n")
        data.optJSONObject("stat")?.let { stat ->
            sb.append("播放：").append(formatCount(stat.optLong("view", 0L)))
                .append(" · 弹幕：").append(formatCount(stat.optLong("danmaku", 0L)))
                .append(" · 点赞：").append(formatCount(stat.optLong("like", 0L)))
                .append("\n")
        }
        sb.append("https://www.bilibili.com/video/").append(bvid)
        return sb.toString().trim()
    }

    private fun formatCount(value: Long): String = when {
        value >= 100_000_000L -> String.format(Locale.US, "%.1f亿", value / 100_000_000.0)
        value >= 10_000L -> String.format(Locale.US, "%.1f万", value / 10_000.0)
        else -> value.toString()
    }

    private fun formatDuration(seconds: Int): String {
        val h = seconds / 3600
        val m = seconds % 3600 / 60
        val s = seconds % 60
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%d:%02d", m, s)
        }
    }

    private fun formatDate(tsSeconds: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date(tsSeconds * 1000L))

    private fun httpsUrl(raw: String): String {
        if (raw.isBlank()) return ""
        return when {
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("http://") -> raw.replaceFirst("http://", "https://")
            else -> raw
        }
    }

    private fun bvidOf(url: String): String? =
        Regex("""BV[0-9A-Za-z]{10}""").find(url)?.value

    companion object {
        private const val API_BASE = "https://api.bilibili.com"
        private const val POPULAR_PAGE_SIZE = 20
        private const val SEARCH_PAGE_SIZE = 30
        private const val WBI_TTL_MS = 6 * 60 * 60 * 1000L

        private const val PREF_COOKIE = "cookie"
        private const val PREF_QUALITY = "quality"

        private const val LOGIN_MESSAGE =
            "关注动态需要登录 B站：请先在扩展的 WebView 里登录，或在扩展设置里填写含 SESSDATA 的 Cookie。"

        private val WBI_FILTER_REGEX = Regex("""[!'()*]""")

        /** Bilibili WBI mixinKey 的字符索引表。 */
        private val MIXIN_KEY_ENC_TAB = intArrayOf(
            46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35,
            27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
            37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4,
            22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52,
        )

        private val ORDER_NAMES = arrayOf("综合", "最新发布", "最多播放", "最多弹幕", "最多收藏")
        private val ORDER_VALUES = listOf("totalrank", "pubdate", "click", "dm", "stow")
        private val DURATION_NAMES = arrayOf("不限时长", "10 分钟以下", "10-30 分钟", "30-60 分钟", "60 分钟以上")
        private val DURATION_VALUES = listOf("", "1", "2", "3", "4")

        private val QUALITY_NAMES = listOf("自动（最高可用）", "1080P", "720P", "480P", "360P")
        private val QUALITY_VALUES = listOf("auto", "80", "64", "32", "16")
    }
}
