package eu.kanade.tachiyomi.animeextension.all.huangguo

import aniyomi.lib.imgserver.ImageServerManager
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import aniyomi.lib.imgserver.ImageServerManager
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * huangguoai.com (黄果短剧) — Chinese short-drama site (AI 短剧 / 漫剧 / 换脸 / 魔改).
 *
 * The site is a server-rendered shell over a plain JSON API, so everything is read from
 * `/api/...` directly:
 *  - lists:   /api/videos, /api/videos/category/<route>, /api/videos/tag/<tag>
 *  - search:  /api/search?q=
 *  - detail:  /api/videos/<id> (carries the episode list)
 *  - playback: POST /api/videos/<id>/episodes/<ep>/playback  ->  signed HLS url
 *
 * The HLS playlist is ordinary AES-128 HLS with absolute key/segment urls on the CDN,
 * so mpv can play it as-is (no proxy, no headers needed).
 */
@Source
abstract class HuangGuo : AnimeHttpSource() {

    override val supportsLatest: Boolean = true

    /**
     * Covers are AES-128-CBC encrypted with a key the site ships to every browser, so the
     * CDN bytes are not a decodable image. The app's image loader cannot be intercepted,
     * hence a localhost server that decrypts on the fly and hands Coil a normal image URL.
     */
    private val imageServer by lazy {
        ImageServerManager(
            client = client,
            userAgent = USER_AGENT,
            referer = "$baseUrl/",
            transform = CoverCrypto::unwrap,
        )
    }

    init {
        runCatching { imageServer.ensureStarted() }
    }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", USER_AGENT)
        .add("Referer", "$baseUrl/")
        .add("Accept", "application/json, text/plain, */*")

    // ============================== Catalogue ==============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        CategoryFilter(),
        SortFilter(),
        TagFilter(),
        TagTextFilter(),
    )

    /** `filters` is null for the browse tabs; [defaultSort] picks their order. */
    private fun listingUrl(page: Int, filters: AnimeFilterList?, defaultSort: String = SORT_KEYS[0]): String {
        val sort = if (filters == null) {
            defaultSort
        } else {
            SORT_KEYS[(filters.getOrNull(1) as? SortFilter)?.state ?: 0]
        }

        val customTag = (filters?.getOrNull(3) as? TagTextFilter)?.state?.trim().orEmpty()
        val pickedTag = (filters?.getOrNull(2) as? TagFilter)?.state?.let { index ->
            if (index in 1 until TAG_VALUES.size) TAG_VALUES[index] else ""
        }.orEmpty()
        val tag = customTag.ifBlank { pickedTag }

        val route = (filters?.getOrNull(0) as? CategoryFilter)?.state?.let { index ->
            CATEGORY_ROUTES.getOrNull(index).orEmpty()
        }.orEmpty()

        return when {
            tag.isNotBlank() -> "$baseUrl/api/videos/tag/${encode(tag)}?page=$page&sort=$sort"
            route == ROUTE_ORIGINAL -> "$baseUrl/api/videos?page=$page&sort=$sort&is_original=1"
            route.isNotBlank() -> "$baseUrl/api/videos/category/$route?page=$page&sort=$sort"
            else -> "$baseUrl/api/videos?page=$page&sort=$sort"
        }
    }

    override fun popularAnimeRequest(page: Int): Request =
        GET(listingUrl(page, null, SORT_KEYS[0]), headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseList(response.body.string())

    override fun latestUpdatesRequest(page: Int): Request =
        GET(listingUrl(page, null, SORT_KEYS[1]), headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseList(response.body.string())

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val url = if (query.isBlank()) {
            listingUrl(page, filters)
        } else {
            "$baseUrl/api/search?q=${encode(query)}&page=$page"
        }
        return GET(url, headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseList(response.body.string())

    private fun parseList(body: String): AnimesPage {
        val data = JSONObject(body).optJSONObject("data") ?: JSONObject()
        val items = data.optJSONArray("items") ?: JSONArray()

        val animes = (0 until items.length()).mapNotNull { index ->
            items.optJSONObject(index)?.toSAnime()
        }

        val pagination = data.optJSONObject("pagination")
        val hasNext = pagination != null && pagination.optInt("page", 1) < pagination.optInt("pages", 1)

        return AnimesPage(animes, hasNext)
    }

    // ============================== Details ==============================

    override fun animeDetailsRequest(anime: SAnime): Request =
        GET("$baseUrl/api/videos/${idOf(anime.url)}", headers)

    override fun animeDetailsParse(response: Response): SAnime {
        val data = JSONObject(response.body.string()).optJSONObject("data")
            ?: throw Exception("黄果短剧：详情接口返回为空")
        return data.toSAnime() ?: throw Exception("黄果短剧：详情接口缺少编号")
    }

    override fun episodeListRequest(anime: SAnime): Request =
        GET("$baseUrl/api/videos/${idOf(anime.url)}", headers)

    override fun episodeListParse(response: Response): List<SEpisode> {
        val id = idOf(response.request.url.toString())
        val data = JSONObject(response.body.string()).optJSONObject("data")
            ?: throw Exception("黄果短剧：选集接口返回为空")

        val episodes = data.optJSONArray("episodes") ?: JSONArray()
        val parsed = (0 until episodes.length()).mapNotNull { index ->
            val episode = episodes.optJSONObject(index) ?: return@mapNotNull null
            if (episode.optInt("status", 1) == 0) return@mapNotNull null
            val number = episode.optInt("ep_num", 0)
            if (number <= 0) return@mapNotNull null
            SEpisode.create().apply {
                url = "$id/$number"
                name = "第 $number 集"
                episode_number = number.toFloat()
            }
        }

        if (parsed.isEmpty()) {
            val total = data.optInt("episode_count", 0)
            if (total <= 0) throw Exception("黄果短剧：这部剧还没有可播放的分集")
            return (total downTo 1).map { number ->
                SEpisode.create().apply {
                    url = "$id/$number"
                    name = "第 $number 集"
                    episode_number = number.toFloat()
                }
            }
        }

        // Aniyomi keeps the position we hand over (sourceOrder) and its default sort walks
        // that list from the end, so hand the episodes over newest-first to display 第1集 on top.
        return parsed.sortedByDescending { it.episode_number }
    }

    // ============================== Playback ==============================

    override fun seasonListRequest(anime: SAnime): Request =
        throw UnsupportedOperationException("黄果短剧：没有分季")

    override fun seasonListParse(response: Response): List<SAnime> = emptyList()

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> = listOf(
        Hoster(hosterName = NAME, hosterUrl = episode.url),
    )

    // Unused: getHosterList / getVideoList 直接接管了播放流程。
    override fun hosterListParse(response: Response): List<Hoster> =
        throw UnsupportedOperationException("黄果短剧：直接请求播放接口")

    override fun videoListParse(response: Response, hoster: Hoster): List<Video> =
        throw UnsupportedOperationException("黄果短剧：直接请求播放接口")

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val parts = hoster.hosterUrl.split("/")
        val id = parts.getOrNull(0).orEmpty()
        val ep = parts.getOrNull(1).orEmpty()
        if (id.isBlank() || ep.isBlank()) throw Exception("黄果短剧：分集地址无效（${hoster.hosterUrl}）")

        val request = POST(
            "$baseUrl/api/videos/$id/episodes/$ep/playback",
            headers,
            "{}".toRequestBody(JSON_MEDIA_TYPE),
        )
        val body = client.newCall(request).awaitSuccess().body.string()

        val root = JSONObject(body)
        if (root.optInt("status", 0) != 1) {
            throw Exception("黄果短剧：播放接口失败（${root.optString("msg")}）")
        }
        val data = root.optJSONObject("data") ?: throw Exception("黄果短剧：播放接口没有返回数据")
        val streams = data.optJSONObject("streams") ?: JSONObject()

        val main = streams.optString("main")
        val hevc = streams.optString("hevc")
        if (main.isBlank() && hevc.isBlank()) throw Exception("黄果短剧：解析不到播放地址")

        return buildList {
            if (main.isNotBlank()) add(Video(videoUrl = main, videoTitle = "HLS", headers = videoHeaders))
            if (hevc.isNotBlank()) add(Video(videoUrl = hevc, videoTitle = "HLS HEVC", headers = videoHeaders))
        }
    }

    private val videoHeaders: Headers by lazy {
        headers.newBuilder()
            .set("Referer", "$baseUrl/")
            .set("Origin", baseUrl)
            .build()
    }

    // ============================== Helpers ==============================

    private fun JSONObject.toSAnime(): SAnime? {
        val id = optInt("id", 0)
        if (id <= 0) return null
        return SAnime.create().apply {
            setUrlWithoutDomain("/video/$id/")
            title = optString("title").ifBlank { "无标题" }
            thumbnail_url = optString("cover").takeIf { it.isNotBlank() }?.let(::coverUrl)
            description = optString("description")
            author = optJSONObject("author")?.optString("name")?.takeIf { it.isNotBlank() }
            genre = optJSONArray("tags")?.let { tags ->
                (0 until tags.length()).map { tags.optString(it) }.filter { it.isNotBlank() }.joinToString(", ")
            }
            status = if (optBoolean("is_finished")) SAnime.COMPLETED else SAnime.ONGOING
            initialized = true
        }
    }

    /**
     * Strips the signed query (the plain path needs no signature, the `auth_key` expires)
     * and routes the image through the decrypting localhost server.
     */
    private fun coverUrl(raw: String): String {
        val stable = raw.substringBefore("?")
        return imageServer.urlFor(stable) ?: stable
    }

    /** `/video/18816/`, `/api/videos/18816` or a full url -> `18816`. */
    private fun idOf(url: String): String {
        val cleaned = url.substringBefore("?").substringBefore("#").trimEnd('/')
        return cleaned.substringAfterLast('/')
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    // ============================== Cover decryption ==============================

    /** AES-128-CBC / NoPadding with the public key the site's browser bundle ships. */
    private object CoverCrypto {
        private const val KEY = "f5d965df75336270"
        private const val IV = "97b60394abc2fbe1"
        private const val BLOCK = 16

        fun unwrap(data: ByteArray): ByteArray {
            if (data.size < BLOCK) return data
            val decrypted = runCatching { decrypt(data) }.getOrNull() ?: return data
            return if (isImage(decrypted)) decrypted else data
        }

        private fun decrypt(data: ByteArray): ByteArray {
            val usable = data.size / BLOCK * BLOCK
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(KEY.toByteArray(Charsets.UTF_8), "AES"),
                IvParameterSpec(IV.toByteArray(Charsets.UTF_8)),
            )
            val head = cipher.doFinal(data, 0, usable)
            return if (usable == data.size) head else head + data.copyOfRange(usable, data.size)
        }

        private fun isImage(data: ByteArray): Boolean = when {
            data.size > 3 && data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte() -> true
            data.size > 8 && data[0] == 0x89.toByte() && data[1] == 'P'.code.toByte() -> true
            data.size > 12 && data.copyOfRange(0, 4).contentEquals("RIFF".toByteArray()) -> true
            data.size > 3 && data[0] == 'G'.code.toByte() && data[1] == 'I'.code.toByte() -> true
            else -> false
        }
    }

    // ============================== Filters ==============================

    private class CategoryFilter : AnimeFilter.Select<String>(
        "分类",
        arrayOf("全部", "短剧", "漫剧", "AI换脸", "AI魔改", "黄果原创"),
    )

    private class SortFilter : AnimeFilter.Select<String>(
        "排序",
        arrayOf("最热", "最新", "最多收藏"),
    )

    private class TagFilter : AnimeFilter.Select<String>("标签", arrayOf("全部") + TAG_VALUES)

    private class TagTextFilter : AnimeFilter.Text("自定义标签（填了优先用这个）")

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private const val NAME = "黄果短剧"
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val ROUTE_ORIGINAL = "original"

        /** Index order matches [CategoryFilter]. */
        private val CATEGORY_ROUTES = arrayOf("", "ai-duanju", "ai-manju", "ai-huanlian", "ai-mogai", ROUTE_ORIGINAL)

        /** Index order matches [SortFilter]; the site only accepts these three keys. */
        private val SORT_KEYS = arrayOf("hot", "new", "collect")

        /** Index order matches [TagFilter] (index 0 is 全部). */
        private val TAG_VALUES = arrayOf(
            "乡村", "荒岛", "性转", "校园", "都市", "游戏", "古风", "娱乐圈", "丧尸", "大女主",
            "现代", "超能力", "职场", "犯罪", "医院", "恐怖", "脑洞", "大男主", "复仇", "民国",
            "悬疑", "宫廷", "冒险", "搞笑", "街访",
            "系统", "重生", "末日", "穿越", "修仙", "仙侠", "奇幻", "灵异", "武侠", "玄幻",
            "科幻", "异界", "后宫", "逆袭", "赘婿", "权谋", "萌宅", "霸总", "豪门", "甜宠",
            "虐恋", "乱伦", "绿帽", "NTR", "SM", "熟女", "公媳", "年下", "叔嫂",
        )
    }
}
