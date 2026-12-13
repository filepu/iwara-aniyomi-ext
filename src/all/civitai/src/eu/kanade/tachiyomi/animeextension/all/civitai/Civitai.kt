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

/**
 * Civitai 视频 / 模型源（默认走 civitai.red 镜像，域名可在设置里改）。
 *
 * 接口实测结论（2026-12）：
 *  - `/api/v1/images` 的 `page` 参数是假的：热门流每页都返回同一批 20 条，
 *    翻页必须用 `cursor`（响应 metadata.nextCursor）。这里自己做 cursor 链。
 *  - `/api/v1/images` 不支持关键词（query/search/q/tag 全被忽略），所以搜索不是搜视频。
 *  - 搜索走 `/api/v1/models?query=`（模型），或 `/api/v1/images?username=`（按作者）。
 *  - 模型单条：`/api/v1/models?ids=<id>`；模型的样片视频在 modelVersions[].images 里。
 *  - 单条/同帖查询必须带 nsfw=X，否则 NSFW 作品返回空。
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

    // cursor 链：key -> 每页的 nextCursor（chain[i] 是第 i+1 页之后要用的 cursor）
    private val cursorChains = HashMap<String, MutableList<String>>()
    private var pendingKey: String? = null
    private var pendingPage: Int = 1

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
        GET(feedUrl(page, "Most Reactions", "Week", "X", null), headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseList(response)

    override fun latestUpdatesRequest(page: Int): Request =
        GET(feedUrl(page, "Newest", "AllTime", "X", null), headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseList(response)

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val q = query.trim()
        val nsfw = NSFW_VALUES.getOrNull((filters.getOrNull(2) as? AnimeFilter.Select<*>)?.state ?: 0).orEmpty()
        val mode = MODE_VALUES.getOrNull((filters.getOrNull(3) as? AnimeFilter.Select<*>)?.state ?: 0) ?: MODE_MODEL
        return when (mode) {
            MODE_USER -> GET(userFeedUrl(page, q, nsfw), headers)
            else -> GET(modelFeedUrl(page, q, nsfw), headers)
        }
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseList(response)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        SortFilter(),
        PeriodFilter(),
        NsfwFilter(),
        SearchModeFilter(),
    )

    private class SortFilter : AnimeFilter.Select<String>(
        "排序（仅视频流）",
        arrayOf("最多反应", "最新", "最多评论"),
    )

    private class PeriodFilter : AnimeFilter.Select<String>(
        "时间（仅视频流）",
        arrayOf("本周", "本月", "今年", "全部"),
    )

    private class NsfwFilter : AnimeFilter.Select<String>(
        "NSFW",
        arrayOf("全部", "仅普通", "普通+软色情", "普通+软+成熟"),
    )

    private class SearchModeFilter : AnimeFilter.Select<String>(
        "搜索范围",
        arrayOf("模型", "作者的作品"),
    )

    /**
     * 视频流 URL。cursor 链：chain[i] 是第 i+1 页要用的 cursor。
     */
    @Synchronized
    private fun feedUrl(page: Int, sort: String, period: String, nsfw: String, query: String?): String {
        val key = "video|$sort|$period|$nsfw|${query.orEmpty()}"
        val cursor = takeCursor(key, page)
        return buildString {
            append(site()).append("/api/v1/images?limit=").append(PAGE_SIZE)
            append("&type=video")
            append("&sort=").append(enc(sort))
            append("&period=").append(period)
            append("&nsfw=").append(nsfw)
            if (!query.isNullOrBlank()) append("&query=").append(enc(query))
            if (!cursor.isNullOrBlank()) append("&cursor=").append(enc(cursor))
        }
    }

    /** 作者作品流（全是视频，可以直接播）。 */
    @Synchronized
    private fun userFeedUrl(page: Int, username: String, nsfw: String): String {
        val key = "user|${username.lowercase()}|$nsfw"
        val cursor = takeCursor(key, page)
        return buildString {
            append(site()).append("/api/v1/images?limit=").append(PAGE_SIZE)
            append("&type=video")
            append("&username=").append(enc(username))
            append("&nsfw=").append(nsfw)
            if (!cursor.isNullOrBlank()) append("&cursor=").append(enc(cursor))
        }
    }

    /** 模型搜索（models 接口的 query 是真的能用）。 */
    @Synchronized
    private fun modelFeedUrl(page: Int, query: String, nsfw: String): String {
        val key = "model|${query.lowercase()}|$nsfw"
        val cursor = takeCursor(key, page)
        return buildString {
            append(site()).append("/api/v1/models?limit=").append(PAGE_SIZE)
            if (query.isNotBlank()) append("&query=").append(enc(query))
            if (nsfw == "None") append("&nsfw=false")
            if (!cursor.isNullOrBlank()) append("&cursor=").append(enc(cursor))
        }
    }

    private fun takeCursor(key: String, page: Int): String? {
        pendingKey = key
        pendingPage = page
        val chain = cursorChains.getOrPut(key) { ArrayList() }
        if (page <= 1) chain.clear()
        return if (page <= 1) null else chain.getOrNull(page - 2) ?: chain.lastOrNull()
    }

    @Synchronized
    private fun recordCursor(next: String) {
        val key = pendingKey ?: return
        if (next.isBlank()) return
        val slot = pendingPage - 1
        if (slot < 0) return
        val chain = cursorChains.getOrPut(key) { ArrayList() }
        while (chain.size < slot) chain.add("")
        if (chain.size == slot) chain.add(next) else chain[slot] = next
    }

    private fun parseList(response: Response): AnimesPage {
        val root = JSONObject(response.body.string())
        if (root.has("error")) throw Exception("Civitai：接口报错（${root.optString("error").take(80)}）")
        val items = root.optJSONArray("items") ?: throw Exception("Civitai：接口返回异常")
        val modelMode = response.request.url.toString().contains("/api/v1/models")
        val list = ArrayList<SAnime>(items.length())
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            list.add(if (modelMode) toModelAnime(item) else toAnime(item))
        }
        val next = root.optJSONObject("metadata")?.optString("nextCursor").orEmpty()
        recordCursor(next)
        val hasNext = items.length() >= PAGE_SIZE && next.isNotBlank()
        return AnimesPage(list, hasNext)
    }

    // ============================== 详情 ==============================

    override fun animeDetailsRequest(anime: SAnime): Request = GET(anime.url, headers)

    override fun animeDetailsParse(response: Response): SAnime {
        val root = JSONObject(response.body.string())
        if (root.has("error")) throw Exception("Civitai：接口报错（${root.optString("error").take(80)}）")
        val item = root.optJSONArray("items")?.optJSONObject(0)
            ?: throw Exception("Civitai：找不到这个视频")
        return if (item.has("modelVersions")) toModelAnime(item) else toAnime(item)
    }

    override fun getAnimeUrl(anime: SAnime): String =
        if (isModelUrl(anime.url)) "${site()}/models/${idOf(anime.url)}" else "${site()}/images/${idOf(anime.url)}"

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

    private fun toModelAnime(item: JSONObject): SAnime {
        val modelId = item.optInt("id")
        val modelName = item.optString("name").ifBlank { "模型 $modelId" }
        val type = item.optString("type")
        val versions = item.optJSONArray("modelVersions")
        val baseModel = versions?.optJSONObject(0)?.optString("baseModel").orEmpty()
        val creator = item.optJSONObject("creator")?.optString("username").orEmpty()
        return SAnime.create().apply {
            url = "${site()}/api/v1/models?ids=$modelId"
            title = modelName
            thumbnail_url = modelCover(item)
            author = creator
            artist = baseModel.takeIf { it.isNotBlank() }
            status = SAnime.UNKNOWN
            genre = listOfNotNull(
                type.takeIf { it.isNotBlank() },
                baseModel.takeIf { it.isNotBlank() },
                "模型",
            ).joinToString(", ")
            description = modelDescribe(item)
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

    private fun modelDescribe(item: JSONObject): String = buildString {
        item.optString("type").takeIf { it.isNotBlank() }
            ?.let { append("类型：").append(it).append("\n") }
        item.optJSONObject("creator")?.optString("username")?.takeIf { it.isNotBlank() }
            ?.let { append("作者：").append(it).append("\n") }
        val versions = item.optJSONArray("modelVersions")
        versions?.optJSONObject(0)?.optString("baseModel")?.takeIf { it.isNotBlank() }
            ?.let { append("基础模型：").append(it).append("\n") }
        if (versions != null) append("版本数：").append(versions.length()).append("\n")
        val stats = item.optJSONObject("stats")
        if (stats != null) {
            append("下载 ").append(stats.optInt("downloadCount"))
            append(" · 点赞 ").append(stats.optInt("thumbsUpCount"))
            append(" · 评论 ").append(stats.optInt("commentCount")).append("\n")
        }
        item.optJSONArray("tags")?.let { tags ->
            if (tags.length() > 0) {
                val list = ArrayList<String>()
                for (i in 0 until minOf(tags.length(), 10)) list.add(tags.optString(i))
                append("标签：").append(list.joinToString(" / ")).append("\n")
            }
        }
        append("NSFW：").append(if (item.optBoolean("nsfw")) "是" else "否").append("\n")
        val desc = stripHtml(item.optString("description"))
        if (desc.isNotBlank()) append("\n简介：\n").append(desc.take(500)).append("\n")
        append("\n网页：").append(site()).append("/models/").append(item.optInt("id"))
    }

    // ============================== 剧集 ==============================

    override fun episodeListRequest(anime: SAnime): Request = GET(anime.url, headers)

    override fun episodeListParse(response: Response): List<SEpisode> {
        val root = JSONObject(response.body.string())
        val self = root.optJSONArray("items")?.optJSONObject(0)
            ?: throw Exception("Civitai：接口没返回数据")
        return if (self.has("modelVersions")) modelEpisodes(self) else postEpisodes(self)
    }

    /** 模型：把每个版本里的视频样片做成剧集。 */
    private fun modelEpisodes(model: JSONObject): List<SEpisode> {
        val versions = model.optJSONArray("modelVersions") ?: JSONArray()
        val out = ArrayList<SEpisode>()
        for (i in 0 until versions.length()) {
            val ver = versions.optJSONObject(i) ?: continue
            val verName = ver.optString("name").ifBlank { "版本 ${i + 1}" }
            val images = ver.optJSONArray("images") ?: continue
            for (j in 0 until images.length()) {
                val img = images.optJSONObject(j) ?: continue
                if (img.optString("type") != "video") continue
                val mediaUrl = img.optString("url")
                if (mediaUrl.isBlank()) continue
                out.add(
                    SEpisode.create().apply {
                        name = "$verName · 视频 ${out.size + 1}"
                        url = mediaUrl
                        episode_number = (out.size + 1).toFloat()
                    },
                )
            }
        }
        if (out.isEmpty()) throw Exception("Civitai：这个模型只有图片，没有可播放的视频样片")
        return out
    }

    /** 视频：同一帖子里所有视频。 */
    private fun postEpisodes(self: JSONObject): List<SEpisode> {
        val postId = self.optLong("postId", 0L)
        val pool = ArrayList<JSONObject>()
        pool.add(self)
        if (postId > 0L) {
            val postRoot = runCatching {
                JSONObject(fetch("${site()}/api/v1/images?postId=$postId&limit=100&nsfw=X"))
            }.getOrNull()
            postRoot?.optJSONArray("items")?.let { items ->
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

    private fun isModelUrl(url: String): Boolean =
        url.contains("/models?") || url.contains("/models/")

    private fun modelCover(item: JSONObject): String {
        val versions = item.optJSONArray("modelVersions") ?: return ""
        for (i in 0 until versions.length()) {
            val images = versions.optJSONObject(i)?.optJSONArray("images") ?: continue
            for (j in 0 until images.length()) {
                val img = images.optJSONObject(j) ?: continue
                val u = img.optString("url")
                if (u.isNotBlank() && img.optString("type") == "image") return u
            }
            for (j in 0 until images.length()) {
                val u = images.optJSONObject(j)?.optString("url").orEmpty()
                if (u.isNotBlank()) return u
            }
        }
        return ""
    }

    private fun stripHtml(s: String): String = s
        .replace(Regex("(?i)<br\\s*/?>"), "\n")
        .replace(Regex("(?i)</p>"), "\n")
        .replace(Regex("<[^>]+>"), " ")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace(Regex("[ \\t]+"), " ")
        .replace(Regex("\\n{3,}"), "\n\n")
        .trim()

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
        Regex("""[?&](?:imageId|ids)=(\d+)""").find(url)?.let { return it.groupValues[1] }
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
        private const val MODE_MODEL = "model"
        private const val MODE_USER = "user"

        private val NSFW_VALUES = arrayOf("X", "None", "Soft", "Mature")
        private val MODE_VALUES = arrayOf(MODE_MODEL, MODE_USER)
    }
}
