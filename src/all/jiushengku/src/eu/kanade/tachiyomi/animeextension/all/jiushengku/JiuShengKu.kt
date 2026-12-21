package eu.kanade.tachiyomi.animeextension.all.jiushengku

import android.text.Html
import android.webkit.WebSettings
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
import keiyoushi.utils.applicationContext
import keiyoushi.utils.parseAs
import kotlinx.serialization.json.Json
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 玖生库资源站源。
 *
 * - 列表、搜索使用 WordPress REST 接口；首页「阅读榜」作为热门。
 * - 帖子 = 番剧，正文预览图 / 视频 = 剧集。
 * - 下载地址通常在付费或积分隐藏区，扩展不绕过限制；请在 WebView 打开原帖查看。
 */
@Source
class JiuShengKu(
    override val lang: String,
    override val id: Long,
) : AniSource() {

    override val name = "玖生库"
    override val baseUrl = "https://jiushengku.com"
    override val supportsLatest = true

    private val webViewUserAgent: String by lazy {
        runCatching { WebSettings.getDefaultUserAgent(applicationContext) }
            .getOrDefault(FALLBACK_USER_AGENT)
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

    // ============================== 列表 ==============================

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", webViewUserAgent)
        .set("Referer", "$baseUrl/")
        .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .set("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("列表来自 WordPress 接口，显示正文预览图；下载地址和隐藏内容需在 WebView 登录并按站点要求查看。热门取自首页阅读榜（最多 6 条）。"),
        BoardFilter(),
        SortFilter(),
        TimeFilter(),
    )

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        val items = parseHotPosts(getDocument(baseUrl))
        if (items.isNotEmpty()) return AnimesPage(items, false)
        return getLatestUpdates(page)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage =
        postsPage(page, "", 0, "date", 0)

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val board = boardOf(filters)
        val sort = sortOf(filters)
        val days = timeOf(filters)
        return postsPage(page, query.trim(), board, sort, days)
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
            thumbnail_url = images.firstOrNull()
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
                    thumbnail_url = absoluteUrl(thumbnail)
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
                thumbnail_url = images.firstOrNull()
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
            absoluteUrl(raw)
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
