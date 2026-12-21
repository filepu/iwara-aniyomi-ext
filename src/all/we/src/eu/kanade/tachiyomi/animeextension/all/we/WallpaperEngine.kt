package eu.kanade.tachiyomi.animeextension.all.we

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import keiyoushi.annotation.Source
import eu.kanade.tachiyomi.network.GET
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 小红车（Wallpaper Engine，Steam 431960）创意工坊浏览源。
 *
 * 只做浏览：列表、搜索、分类筛选、详情（封面 / 简介 / 标签 / 订阅数 / 大小）。
 * 创意工坊的作品是 Steam 加密的 .pkg，且匿名账号拿不到 431960 的下载许可，
 * 所以这里不提供播放；点「在浏览器打开」会进入 Steam 作品页订阅下载。
 *
 * WebView 与扩展共享 Aniyomi 的 CookieManager：在工坊里登录 Steam 后，列表和详情请求
 * 会自动带上登录态（例如年龄分级 / 成人内容需要的会话）。
 */
@Source
class WallpaperEngine(
    override val lang: String,
    override val id: Long,
) : AnimeHttpSource() {

    override val name = "小红车工坊"
    // 源码页 / 扩展详情页的 WebView 默认打开 baseUrl，所以直接指到小红车工坊。
    override val baseUrl = "$SITE/app/$APP_ID/workshop/"
    override val supportsLatest = true

    override fun getHomeUrl(): String = baseUrl

    // ============================== 列表 ==============================

    /** 「在浏览器打开 / WebView」必须进 Steam 作品页，不能进详情用的 WebAPI 地址。 */
    override fun getAnimeUrl(anime: SAnime): String =
        "$SITE/sharedfiles/filedetails/?id=${idOf(anime.url)}"

    override fun getEpisodeUrl(episode: SEpisode): String = episode.url

    override fun popularAnimeRequest(page: Int): Request =
        GET(browseUrl(page, SORT_TREND), headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseList(response)

    override fun latestUpdatesRequest(page: Int): Request =
        GET(browseUrl(page, SORT_RECENT), headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseList(response)

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val tag = TAG_VALUES.getOrNull((filters.getOrNull(0) as? AnimeFilter.Select<*>)?.state ?: 0)
            .orEmpty()
        val days = DAY_VALUES.getOrNull((filters.getOrNull(1) as? AnimeFilter.Select<*>)?.state ?: 0)
            .orEmpty()
        val age = AGE_VALUES.getOrNull((filters.getOrNull(2) as? AnimeFilter.Select<*>)?.state ?: 0)
            .orEmpty()
        return GET(
            browseUrl(
                page,
                SORT_TREND,
                query,
                listOf(tag, age).filter { it.isNotBlank() },
                days,
            ),
            headers,
        )
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseList(response)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        TagFilter(),
        PeriodFilter(),
        AgeFilter(),
    )

    private class TagFilter : AnimeFilter.Select<String>("分类", TAG_NAMES)

    private class PeriodFilter : AnimeFilter.Select<String>("时间", DAY_NAMES)

    private class AgeFilter : AnimeFilter.Select<String>("年龄分级", AGE_NAMES)

    private fun browseUrl(
        page: Int,
        sort: String,
        query: String? = null,
        tags: List<String> = emptyList(),
        days: String? = null,
    ): String {
        val sb = StringBuilder(SITE)
        sb.append("/workshop/browse/?appid=").append(APP_ID)
        sb.append("&section=readytouseitems&browsesort=").append(sort)
        sb.append("&p=").append(page)
        if (!query.isNullOrBlank()) sb.append("&searchtext=").append(enc(query))
        tags.filter { it.isNotBlank() }.forEach {
            sb.append("&requiredtags%5B%5D=").append(enc(it))
        }
        if (!days.isNullOrBlank()) sb.append("&days=").append(days)
        return sb.toString()
    }

    private fun parseList(response: Response): AnimesPage {
        val body = response.body.string().replace("\\\"", "\"")
        val start = body.indexOf("\"results\":[")
        if (start < 0) {
            throw Exception("小红车工坊：Steam 返回了无法解析的页面（可能是临时限流，稍后再试）")
        }
        val slice = body.substring(start, minOf(body.length, start + 600_000))
        val chunks = slice.split("\"publishedfileid\":\"").drop(1)
        val list = ArrayList<SAnime>(chunks.size)
        for (chunk in chunks) {
            val id = chunk.substringBefore('"')
            if (id.isEmpty() || !id.all { it.isDigit() }) continue
            val title = field(chunk, "title")?.trim().orEmpty()
            if (title.isEmpty()) continue
            val preview = field(chunk, "preview_url").orEmpty()
            val summary = field(chunk, "short_description").orEmpty()
            list.add(
                SAnime.create().apply {
                    url = "$SITE/sharedfiles/filedetails/?id=$id"
                    this.title = title
                    thumbnail_url = preview
                    description = summary
                    initialized = false
                },
            )
        }
        return AnimesPage(list, chunks.size >= 20)
    }

    /** 从一页 SSR JSON 的某个作品片段里取出字符串字段。 */
    private fun field(chunk: String, name: String): String? {
        val head = chunk.substring(0, minOf(chunk.length, 8_000))
        val match = Regex("\"$name\":\"((?:[^\"\\\\]|\\\\.)*)\"").find(head) ?: return null
        return unescape(match.groupValues[1])
    }

    private fun unescape(raw: String): String {
        if (!raw.contains('\\')) return raw
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '\\' && i + 1 < raw.length) {
                when (val n = raw[i + 1]) {
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    '"' -> { sb.append('"'); i += 2 }
                    '\'' -> { sb.append('\''); i += 2 }
                    '/' -> { sb.append('/'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    'u' -> {
                        if (i + 6 <= raw.length) {
                            val hex = raw.substring(i + 2, i + 6).toIntOrNull(16)
                            if (hex != null) sb.append(hex.toChar()) else sb.append('?')
                            i += 6
                        } else {
                            i += 2
                        }
                    }
                    else -> { sb.append(n); i += 2 }
                }
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    // ============================== 详情 ==============================

    override fun animeDetailsRequest(anime: SAnime): Request =
        detailsRequest(idOf(anime.url))

    override fun animeDetailsParse(response: Response): SAnime {
        val id = idOf(response.request.url.toString())
        val data = parseDetails(response)
        val tags = tagsOf(data)
        return SAnime.create().apply {
            url = "$SITE/sharedfiles/filedetails/?id=$id"
            title = data.optString("title").ifBlank { "作品 $id" }
            thumbnail_url = data.optString("preview_url")
            author = "Steam 创意工坊 · 小红车"
            status = SAnime.UNKNOWN
            genre = tags.joinToString(", ")
            description = buildDescription(data, tags)
        }
    }

    /**
     * Aniyomi 的社区页面很容易被匿名请求限流（429）。详情改走 ISteamRemoteStorage 接口，
     * 它本身已经返回标题、预览、标签、简介和统计；占位剧集由 getEpisodeList 直接给出。
     */
    private fun detailsRequest(id: String): Request {
        val form = FormBody.Builder()
            .add("itemcount", "1")
            .add("publishedfileids[0]", id)
            .build()
        return Request.Builder()
            .url("$API_URL&id=$id")
            .post(form)
            .headers(headers)
            .build()
    }

    private fun parseDetails(response: Response): JSONObject {
        if (!response.isSuccessful) throw Exception("小红车工坊：Steam 接口 ${response.code}")
        val root = JSONObject(response.body.string())
        val arr = root.optJSONObject("response")?.optJSONArray("publishedfiledetails")
            ?: throw Exception("小红车工坊：Steam 没有返回数据")
        val obj = arr.optJSONObject(0) ?: throw Exception("小红车工坊：这个作品不存在")
        if (obj.optInt("result", 1) != 1) throw Exception("小红车工坊：作品已下架或不可见")
        return obj
    }

    private fun tagsOf(data: JSONObject): List<String> {
        val arr = data.optJSONArray("tags") ?: return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val label = obj.optString("display_name").ifBlank { obj.optString("tag") }
            if (label.isNotBlank()) out.add(label)
        }
        return out
    }

    private fun buildDescription(data: JSONObject, tags: List<String>): String {
        val sb = StringBuilder()
        val body = stripBbcode(data.optString("description")).trim()
        if (body.isNotEmpty()) sb.append(body).append("\n\n")
        sb.append("——————\n")
        sb.append("订阅 ").append(countOf(data.optString("subscriptions")))
        sb.append(" · 浏览 ").append(countOf(data.optString("views")))
        sb.append(" · 收藏 ").append(countOf(data.optString("favorited"))).append("\n")
        sb.append("大小 ").append(sizeOf(data.optString("file_size")))
        val created = data.optLong("time_created", 0L)
        val updated = data.optLong("time_updated", 0L)
        if (created > 0L) sb.append(" · 发布 ").append(dateOf(created))
        if (updated > 0L && updated != created) sb.append(" · 更新 ").append(dateOf(updated))
        sb.append("\n")
        if (tags.isNotEmpty()) sb.append("标签 ").append(tags.joinToString(" / ")).append("\n")
        sb.append("\n这个源只做浏览，不提供在线播放或下载。\n")
        sb.append("点右上角「在浏览器打开」可以进 Steam 作品页订阅下载。")
        return sb.toString()
    }

    // ============================== 播放（不提供） ==============================

    /** 不需要请求网络；固定给一个占位，详情页才不会显示 0 个剧集。 */
    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> =
        placeholderEpisodes(idOf(anime.url))

    override fun episodeListRequest(anime: SAnime): Request =
        detailsRequest(idOf(anime.url))

    override fun episodeListParse(response: Response): List<SEpisode> =
        placeholderEpisodes(idOf(response.request.url.toString()))

    private fun placeholderEpisodes(id: String): List<SEpisode> =
        listOf(
            SEpisode.create().apply {
                url = "$SITE/sharedfiles/filedetails/?id=$id"
                name = "仅浏览 · 请在浏览器打开作品页"
                episode_number = 1f
                scanlator = "小红车工坊"
            },
        )

    override suspend fun getSeasonList(anime: SAnime): List<SAnime> = emptyList()

    override fun seasonListRequest(anime: SAnime): Request =
        throw UnsupportedOperationException("小红车工坊：没有分季")

    override fun seasonListParse(response: Response): List<SAnime> = emptyList()

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> =
        throw Exception("小红车工坊只做浏览，播放请到 Steam 订阅下载")

    override fun hosterListParse(response: Response): List<Hoster> =
        throw UnsupportedOperationException("小红车工坊：不提供播放")

    override fun videoListParse(response: Response, hoster: Hoster): List<Video> =
        throw UnsupportedOperationException("小红车工坊：不提供播放")

    override suspend fun getVideoList(hoster: Hoster): List<Video> =
        throw Exception("小红车工坊只做浏览，播放请到 Steam 订阅下载")

    // ============================== 工具 ==============================

    private fun idOf(url: String): String {
        Regex("""[?&]id=(\d+)""").find(url)?.let { return it.groupValues[1] }
        return Regex("""\d{3,}""").find(url)?.value ?: url.substringAfterLast('/')
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun stripBbcode(input: String): String {
        var s = input
        s = Regex("""\[/?(b|i|u|s|url|img|list|\*|h[1-6]|quote|code|spoiler|table|tr|td|th|hr|center|left|right|size|color|font)[^\]]*]""", RegexOption.IGNORE_CASE)
            .replace(s, "")
        s = Regex("""\[/?[a-z]+[^\]]*]""", RegexOption.IGNORE_CASE).replace(s, "")
        s = s.replace("[/*]", "").replace("[*]", "· ")
        return s.replace("\r\n", "\n").replace(Regex("\n{3,}"), "\n\n")
    }

    private fun countOf(raw: String): String {
        val n = raw.toLongOrNull() ?: return raw
        return when {
            n >= 100_000_000L -> String.format(Locale.US, "%.1f亿", n / 100_000_000.0)
            n >= 10_000L -> String.format(Locale.US, "%.1f万", n / 10_000.0)
            else -> n.toString()
        }
    }

    private fun sizeOf(raw: String): String {
        val n = raw.toLongOrNull() ?: return "未知"
        return when {
            n >= 1073741824L -> String.format(Locale.US, "%.1f GB", n / 1073741824.0)
            n >= 1048576L -> String.format(Locale.US, "%.0f MB", n / 1048576.0)
            n >= 1024L -> String.format(Locale.US, "%.0f KB", n / 1024.0)
            else -> "$n B"
        }
    }

    private fun dateOf(sec: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(sec * 1000L))

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("User-Agent", DESKTOP_UA)
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .add("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")

    companion object {
        private const val SITE = "https://steamcommunity.com"
        private const val APP_ID = "431960"
        private const val API_URL = "https://api.steampowered.com/ISteamRemoteStorage/GetPublishedFileDetails/v1/?format=json"
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val SORT_TREND = "trend"
        private const val SORT_RECENT = "mostrecent"

        private val TAG_NAMES = arrayOf(
            "全部", "视频", "场景", "动漫", "4K", "1080p", "音乐", "自然", "赛博朋克", "像素", "网页", "应用",
        )
        private val TAG_VALUES = arrayOf(
            "", "Video", "Scene", "Anime", "4K", "1080p", "Music", "Nature", "Cyberpunk", "Pixel", "Web", "Application",
        )
        private val AGE_NAMES = arrayOf(
            "全部", "Everyone（全年龄）", "Questionable（擦边）", "Mature（R-18）",
        )
        private val AGE_VALUES = arrayOf("", "Everyone", "Questionable", "Mature")
        private val DAY_NAMES = arrayOf("不限时间", "最近一周", "最近一月", "最近一年")
        private val DAY_VALUES = arrayOf("", "7", "30", "365")
    }
}
