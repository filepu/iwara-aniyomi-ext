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
        val sort = sortOf(filters)
        val tags = buildList {
            add(typeOf(filters))
            add(categoryOf(filters))
            add(ageOf(filters))
            add(resolutionOf(filters))
            addAll(selectedTags(filters.filterIsInstance<GenreFilter>().firstOrNull()))
            addAll(selectedTags(filters.filterIsInstance<FeatureFilter>().firstOrNull()))
        }.filter { it.isNotBlank() }.distinct()
        return GET(
            browseUrl(
                page,
                sort.first,
                query,
                tags,
                sort.second,
            ),
            headers,
        )
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseList(response)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("排序里的「热门·今日/本周/本月/本年」对应 Steam 的趋势时间窗；最新、更新、评分、订阅不叠加时间窗。"),
        SortFilter(),
        TypeFilter(),
        CategoryFilter(),
        AgeFilter(),
        ResolutionFilter(),
        AnimeFilter.Header("风格和特性可多选；多选时要求作品同时带有这些标签。"),
        GenreFilter(),
        FeatureFilter(),
    )

    /** 下拉筛选：显示中文标签，提交 Steam 的原始 tag 值。 */
    private open class OptionFilter(
        name: String,
        private val options: Array<Pair<String, String>>,
    ) : AnimeFilter.Select<String>(name, options.map { it.first }.toTypedArray()) {
        val selected: String get() = options.getOrNull(state)?.second.orEmpty()
    }

    private class SortFilter :
        AnimeFilter.Select<String>("排序 / 时间", SORT_NAMES, SORT_DEFAULT)

    private class TypeFilter : OptionFilter("类型", TYPE_OPTIONS)

    private class CategoryFilter : OptionFilter("子类别", CATEGORY_OPTIONS)

    private class AgeFilter : OptionFilter("年龄分级", AGE_OPTIONS)

    private class ResolutionFilter : OptionFilter("分辨率", RESOLUTION_OPTIONS)

    private class GenreFilter : CheckBoxFilterList("风格", GENRE_OPTIONS)

    private class FeatureFilter : CheckBoxFilterList("特性", FEATURE_OPTIONS)

    private class TagCheckBox(label: String, val value: String) : AnimeFilter.CheckBox(label)

    private open class CheckBoxFilterList(
        name: String,
        options: Array<Pair<String, String>>,
    ) : AnimeFilter.Group<AnimeFilter.CheckBox>(
        name,
        options.map { TagCheckBox(it.first, it.second) },
    )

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

    private fun sortOf(filters: AnimeFilterList): Pair<String, String?> {
        val state = filters.filterIsInstance<SortFilter>().firstOrNull()?.state ?: SORT_DEFAULT
        return SORT_VALUES.getOrNull(state) ?: SORT_VALUES[SORT_DEFAULT]
    }

    private fun typeOf(filters: AnimeFilterList): String =
        filters.filterIsInstance<TypeFilter>().firstOrNull()?.selected.orEmpty()

    private fun categoryOf(filters: AnimeFilterList): String =
        filters.filterIsInstance<CategoryFilter>().firstOrNull()?.selected.orEmpty()

    private fun ageOf(filters: AnimeFilterList): String =
        filters.filterIsInstance<AgeFilter>().firstOrNull()?.selected.orEmpty()

    private fun resolutionOf(filters: AnimeFilterList): String =
        filters.filterIsInstance<ResolutionFilter>().firstOrNull()?.selected.orEmpty()

    private fun selectedTags(group: AnimeFilter.Group<AnimeFilter.CheckBox>?): List<String> =
        group?.state?.filter { it.state }?.mapNotNull { (it as? TagCheckBox)?.value }.orEmpty()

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
        private const val SORT_DEFAULT = 1

        private val SORT_NAMES = arrayOf(
            "热门 · 今日（24 小时）",
            "热门 · 本周（7 天）",
            "热门 · 本月（30 天）",
            "热门 · 本年（365 天）",
            "最新发布",
            "最近更新",
            "最高评分",
            "最多订阅",
        )
        private val SORT_VALUES = arrayOf<Pair<String, String?>>(
            "trend" to "1",
            "trend" to "7",
            "trend" to "30",
            "trend" to "365",
            "mostrecent" to null,
            "lastupdated" to null,
            "toprated" to null,
            "totaluniquesubscribers" to null,
        )

        private val TYPE_OPTIONS = arrayOf(
            Pair("全部", ""),
            Pair("场景", "Scene"),
            Pair("视频", "Video"),
            Pair("应用程序", "Application"),
            Pair("网页", "Web"),
        )
        private val CATEGORY_OPTIONS = arrayOf(
            Pair("全部", ""),
            Pair("壁纸", "Wallpaper"),
            Pair("预设", "Preset"),
            Pair("素材", "Asset"),
        )
        private val AGE_OPTIONS = arrayOf(
            Pair("全部", ""),
            Pair("Everyone 全年龄", "Everyone"),
            Pair("Questionable 擦边", "Questionable"),
            Pair("Mature R-18", "Mature"),
        )
        private val RESOLUTION_OPTIONS = arrayOf(
            Pair("全部", ""),
            Pair("标清", "Standard Definition"),
            Pair("1280 × 720 (720p)", "1280 x 720"),
            Pair("1366 × 768", "1366 x 768"),
            Pair("1920 × 1080 (1080p)", "1920 x 1080"),
            Pair("2560 × 1440 (2K)", "2560 x 1440"),
            Pair("3840 × 2160 (4K)", "3840 x 2160"),
            Pair("超宽屏·标清", "Ultrawide Standard Definition"),
            Pair("超宽 2560 × 1080", "Ultrawide 2560 x 1080"),
            Pair("超宽 3440 × 1440", "Ultrawide 3440 x 1440"),
            Pair("双屏·标清", "Dual Standard Definition"),
            Pair("双屏 3840 × 1080", "Dual 3840 x 1080"),
            Pair("双屏 5120 × 1440", "Dual 5120 x 1440"),
            Pair("双屏 7680 × 2160", "Dual 7680 x 2160"),
            Pair("三屏·标清", "Triple Standard Definition"),
            Pair("三屏 4096 × 768", "Triple 4096 x 768"),
            Pair("三屏 5760 × 1080", "Triple 5760 x 1080"),
            Pair("三屏 7680 × 1440", "Triple 7680 x 1440"),
            Pair("三屏 11520 × 2160", "Triple 11520 x 2160"),
            Pair("竖屏·标清", "Portrait Standard Definition"),
            Pair("竖屏 720 × 1280", "Portrait 720 x 1280"),
            Pair("竖屏 1080 × 1920", "Portrait 1080 x 1920"),
            Pair("竖屏 1440 × 2560", "Portrait 1440 x 2560"),
            Pair("竖屏 2160 × 3840", "Portrait 2160 x 3840"),
            Pair("其他分辨率", "Other resolution"),
            Pair("动态分辨率", "Dynamic resolution"),
        )
        private val GENRE_OPTIONS = arrayOf(
            Pair("抽象", "Abstract"),
            Pair("动物", "Animal"),
            Pair("动漫", "Anime"),
            Pair("卡通", "Cartoon"),
            Pair("CGI", "CGI"),
            Pair("赛博朋克", "Cyberpunk"),
            Pair("奇幻", "Fantasy"),
            Pair("游戏", "Game"),
            Pair("女性", "Girls"),
            Pair("男性", "Guys"),
            Pair("风景", "Landscape"),
            Pair("中世纪", "Medieval"),
            Pair("梗图", "Memes"),
            Pair("MMD", "MMD"),
            Pair("音乐", "Music"),
            Pair("自然", "Nature"),
            Pair("像素", "Pixel art"),
            Pair("放松", "Relaxing"),
            Pair("复古", "Retro"),
            Pair("科幻", "Sci-Fi"),
            Pair("体育", "Sports"),
            Pair("科技", "Technology"),
            Pair("影视", "Television"),
            Pair("载具", "Vehicle"),
            Pair("未指定", "Unspecified"),
        )
        private val FEATURE_OPTIONS = arrayOf(
            Pair("已批准", "Approved"),
            Pair("音频响应", "Audio responsive"),
            Pair("3D", "3D"),
            Pair("可自定义", "Customizable"),
            Pair("骨骼变形", "Puppet Warp"),
            Pair("HDR", "HDR"),
            Pair("媒体集成", "Media Integration"),
            Pair("用户快捷键", "User Shortcut"),
            Pair("视频纹理", "Video Texture"),
            Pair("素材包", "Asset Pack"),
        )
    }
}
