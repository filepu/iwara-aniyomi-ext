package eu.kanade.tachiyomi.animeextension.all.civitai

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
import keiyoushi.annotation.Source
import keiyoushi.utils.addEditTextPreference
import keiyoushi.utils.delegate
import keiyoushi.utils.getPreferencesLazy
import okhttp3.Headers
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale

/**
 * Civitai 视频源（默认走 civitai.red 镜像，域名可在设置里改）。
 *
 * 用的是 Civitai 公开 v1 接口：
 *  - 列表 / 搜索：`/api/v1/images?type=video&sort=&period=&nsfw=&query=&page=`
 *  - 单条：`/api/v1/images?imageId=`
 *  - 同一帖子的全部媒体：`/api/v1/images?postId=`
 *
 * 一条作品 = 一个视频；剧集 = 该帖子里所有视频（图片跳过，播放器放不了图片）。
 * 注意：媒体（mp4 / 封面）走 `image.civitai.com`，国内可能需要代理。
 */
@Source
class Civitai(
    override val lang: String,
    override val id: Long,
) : AnimeHttpSource(), ConfigurableAnimeSource {

    override val name = "Civitai 视频"
    override val baseUrl = "https://civitai.red"
    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private val sitePref by preferences.delegate(PREF_SITE, DEFAULT_SITE)

    private fun site(): String = sitePref.trim().trimEnd('/').ifBlank { DEFAULT_SITE }

    // ============================== 设置 ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addEditTextPreference(
            key = PREF_SITE,
            default = DEFAULT_SITE,
            title = "站点域名",
            summary = "默认 $DEFAULT_SITE；可以换成 https://civitai.com 或别的镜像",
            validate = { it.isBlank() || it.startsWith("http") },
            validationMessage = { "要写成 https:// 开头的完整地址" },
        )
    }

    // ============================== 列表 ==============================

    override fun popularAnimeRequest(page: Int): Request =
        GET(feedUrl(page, "Most Reactions", "Week", null), headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseList(response)

    override fun latestUpdatesRequest(page: Int): Request =
        GET(feedUrl(page, "Newest", "AllTime", null), headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseList(response)

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val sort = SORT_VALUES.getOrNull((filters[0] as AnimeFilter.Select<*>).state).orEmpty()
        val period = PERIOD_VALUES.getOrNull((filters[1] as AnimeFilter.Select<*>).state).orEmpty()
        val nsfw = NSFW_VALUES.getOrNull((filters[2] as AnimeFilter.Select<*>).state).orEmpty()
        return GET(feedUrl(page, sort, period, nsfw, query), headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseList(response)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        SortFilter(),
        PeriodFilter(),
        NsfwFilter(),
    )

    private class SortFilter : AnimeFilter.Select<String>(
        "排序",
        arrayOf("最多反应", "最新", "最多评论"),
    )

    private class PeriodFilter : AnimeFilter.Select<String>(
        "时间",
        arrayOf("本周", "本月", "今年", "全部"),
    )

    private class NsfwFilter : AnimeFilter.Select<String>(
        "NSFW",
        arrayOf("全部", "仅普通", "普通+软色情", "普通+软+成熟"),
    )

    private fun feedUrl(
        page: Int,
        sort: String,
        period: String,
        nsfw: String?,
        query: String? = null,
    ): String = buildString {
        append(site()).append("/api/v1/images?limit=").append(PAGE_SIZE)
        append("&page=").append(page)
        append("&type=video")
        append("&sort=").append(enc(sort))
        append("&period=").append(period)
        append("&nsfw=").append(nsfw ?: "X")
        if (!query.isNullOrBlank()) append("&query=").append(enc(query))
    }

    private fun parseList(response: Response): AnimesPage {
        val root = JSONObject(response.body.string())
        val items = root.optJSONArray("items") ?: throw Exception("Civitai：接口返回异常")
        val list = ArrayList<SAnime>(items.length())
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            list.add(toAnime(item))
        }
        val hasNext = items.length() >= PAGE_SIZE
        return AnimesPage(list, hasNext)
    }

    // ============================== 详情 ==============================

    override fun animeDetailsRequest(anime: SAnime): Request = GET(anime.url, headers)

    override fun animeDetailsParse(response: Response): SAnime {
        val root = JSONObject(response.body.string())
        val item = root.optJSONArray("items")?.optJSONObject(0)
            ?: throw Exception("Civitai：找不到这个视频")
        return toAnime(item)
    }

    override fun getAnimeUrl(anime: SAnime): String = "${site()}/images/${idOf(anime.url)}"

    private fun toAnime(item: JSONObject): SAnime {
        val mediaId = item.optInt("id")
        val user = item.optString("username").ifBlank { "civitai" }
        val prompt = promptOf(item)
        val created = item.optString("createdAt").take(10)
        return SAnime.create().apply {
            url = "${site()}/api/v1/images?imageId=$mediaId&nsfw=X"
            title = when {
                prompt.isNotBlank() -> prompt.take(60)
                else -> "$user · $created"
            }
            thumbnail_url = thumbnailOf(item)
            author = user
            artist = item.optString("baseModel").takeIf { it.isNotBlank() }
            status = SAnime.UNKNOWN
            genre = listOfNotNull(
                item.optString("type").takeIf { it.isNotBlank() },
                item.optString("baseModel").takeIf { it.isNotBlank() },
                item.optString("nsfwLevel").takeIf { it.isNotBlank() },
            ).joinToString(", ")
            description = describe(item, mediaId, user, prompt, created)
        }
    }

    private fun describe(
        item: JSONObject,
        mediaId: Int,
        user: String,
        prompt: String,
        created: String,
    ): String = buildString {
        append("作者：").append(user).append("\n")
        val w = item.optInt("width")
        val h = item.optInt("height")
        if (w > 0 && h > 0) append("尺寸：").append(w).append("×").append(h).append("\n")
        item.optString("baseModel").takeIf { it.isNotBlank() }
            ?.let { append("模型：").append(it).append("\n") }
        val stats = item.optJSONObject("stats")
        if (stats != null) {
            append("点赞 ").append(stats.optInt("likeCount"))
            append(" · 收藏 ").append(stats.optInt("heartCount"))
            append(" · 评论 ").append(stats.optInt("commentCount")).append("\n")
        }
        if (created.isNotBlank()) append("发布：").append(created).append("\n")
        append("NSFW：").append(item.optString("nsfwLevel").ifBlank { "?" }).append("\n")
        if (prompt.isNotBlank()) append("\n提示词：\n").append(prompt).append("\n")
        append("\n网页：").append(site()).append("/images/").append(mediaId)
    }

    // ============================== 剧集 ==============================

    override fun episodeListRequest(anime: SAnime): Request = GET(anime.url, headers)

    override fun episodeListParse(response: Response): List<SEpisode> {
        val root = JSONObject(response.body.string())
        val self = root.optJSONArray("items")?.optJSONObject(0)
            ?: throw Exception("Civitai：只有一条视频，但接口没返回数据")
        val postId = self.optLong("postId", 0L)
        val pool = ArrayList<JSONObject>()
        pool.add(self)
        if (postId > 0L) {
            val postRoot = runCatching { JSONObject(fetch("${site()}/api/v1/images?postId=$postId&limit=100&nsfw=X")) }.getOrNull()
            val items = postRoot?.optJSONArray("items")
            if (items != null) {
                for (i in 0 until items.length()) {
                    val obj = items.optJSONObject(i) ?: continue
                    if (obj.optInt("id") == self.optInt("id")) continue
                    pool.add(obj)
                }
            }
        }
        val videos = pool.filter { it.optString("type") == "video" && it.optString("url").isNotBlank() }
        if (videos.isEmpty()) throw Exception("Civitai：这个帖子没有可播放的视频")
        return videos.mapIndexed { index, obj ->
            val w = obj.optInt("width")
            val h = obj.optInt("height")
            SEpisode.create().apply {
                name = if (videos.size > 1 && w > 0 && h > 0) "视频 ${index + 1} · ${w}×$h" else "播放"
                url = obj.optString("url")
                episode_number = (index + 1).toFloat()
            }
        }.sortedByDescending { it.episode_number }
    }

    // ============================== 播放 ==============================

    override fun seasonListRequest(anime: SAnime): Request =
        throw UnsupportedOperationException("Civitai：没有分季")

    override fun seasonListParse(response: Response): List<SAnime> = emptyList()

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> = listOf(
        Hoster(hosterName = "Civitai", hosterUrl = episode.url),
    )

    override fun hosterListParse(response: Response): List<Hoster> =
        throw UnsupportedOperationException("Civitai：直链不需要二次解析")

    override fun videoListParse(response: Response, hoster: Hoster): List<Video> =
        throw UnsupportedOperationException("Civitai：直链不需要二次解析")

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        if (url.isBlank()) throw Exception("Civitai：这条视频没有地址")
        return listOf(Video(videoUrl = url, videoTitle = "原画", headers = mediaHeaders()))
    }

    // ============================== 工具 ==============================

    private fun mediaHeaders(): Headers = headers.newBuilder()
        .set("Referer", "${site()}/")
        .set("Accept", "*/*")
        .build()

    private fun fetch(url: String): String {
        val request = Request.Builder().url(url).headers(headers).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw Exception("Civitai：接口 ${response.code}")
            return response.body.string()
        }
    }

    private fun thumbnailOf(item: JSONObject): String {
        item.optJSONObject("thumbnail")?.optString("url")?.takeIf { it.isNotBlank() }?.let { return it }
        item.optString("url").takeIf { it.isNotBlank() }?.let { return it }
        return ""
    }

    private fun promptOf(item: JSONObject): String {
        val meta = item.optJSONObject("meta") ?: return ""
        return meta.optString("prompt").trim()
    }

    private fun idOf(url: String): String {
        Regex("""[?&]imageId=(\d+)""").find(url)?.let { return it.groupValues[1] }
        Regex("""(\d{3,})""").find(url)?.let { return it.groupValues[1] }
        throw Exception("Civitai：看不懂这个作品地址")
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Accept", "application/json, text/plain, */*")

    companion object {
        private const val DEFAULT_SITE = "https://civitai.red"
        private const val PAGE_SIZE = 20
        private const val PREF_SITE = "site"

        private val SORT_VALUES = arrayOf("Most Reactions", "Newest", "Most Comments")
        private val PERIOD_VALUES = arrayOf("Week", "Month", "Year", "AllTime")
        private val NSFW_VALUES = arrayOf("X", "None", "Soft", "Mature")
    }
}
