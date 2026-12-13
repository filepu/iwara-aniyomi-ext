package eu.kanade.tachiyomi.animeextension.all.asmrone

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
import okhttp3.Headers
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale

/**
 * asmr.one（ASMR 音声站，内容来自 DLsite / 同人音声）。
 *
 * 数据全部走公开 API：
 *  - 列表 / 搜索：`/api/works`、`/api/search/{关键词}`
 *  - 详情：`/api/work/{id}`
 *  - 音轨：`/api/tracks/{id}`，每条音轨自带 `mediaStreamUrl` 直链（支持 Range），
 *    所以不需要登录也能播放。
 *
 * Aniyomi 播放器是 ExoPlayer，音频文件能直接播（画面是黑的，声音正常）。
 */
@Source
class AsmrOne(
    override val lang: String,
    override val id: Long,
) : AnimeHttpSource() {

    override val name = "ASMR.one"
    override val baseUrl = "https://asmr.one"
    override val supportsLatest = true

    // ============================== 列表 ==============================

    override fun popularAnimeRequest(page: Int): Request =
        GET("$API/works?order=dl_count&sort=desc&page=$page&pageSize=20&subtitle=0", headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseList(response)

    override fun latestUpdatesRequest(page: Int): Request =
        GET("$API/works?order=release&sort=desc&page=$page&pageSize=20&subtitle=0", headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseList(response)

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val order = ORDER_VALUES.getOrNull((filters[0] as AnimeFilter.Select<*>).state).orEmpty()
        val subtitle = if ((filters[1] as AnimeFilter.Select<*>).state == 1) "1" else "0"
        return if (query.isBlank()) {
            GET("$API/works?order=$order&sort=desc&page=$page&pageSize=20&subtitle=$subtitle", headers)
        } else {
            GET("$API/search/${enc(query)}?page=$page&pageSize=20&subtitle=$subtitle", headers)
        }
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseList(response)

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        OrderFilter(),
        SubtitleFilter(),
    )

    private class OrderFilter : AnimeFilter.Select<String>("排序", ORDER_NAMES)

    private class SubtitleFilter : AnimeFilter.Select<String>("字幕", arrayOf("全部", "只有带字幕"))

    private fun parseList(response: Response): AnimesPage {
        val root = JSONObject(response.body.string())
        val works = root.optJSONArray("works") ?: throw Exception("ASMR.one：接口返回异常")
        val list = ArrayList<SAnime>(works.length())
        for (i in 0 until works.length()) {
            val obj = works.optJSONObject(i) ?: continue
            list.add(toAnime(obj))
        }
        val pagination = root.optJSONObject("pagination")
        val total = pagination?.optInt("totalCount", 0) ?: 0
        val pageSize = pagination?.optInt("pageSize", 20) ?: 20
        val current = pagination?.optInt("currentPage", 1) ?: 1
        val hasNext = total > 0 && current * pageSize < total
        return AnimesPage(list, hasNext)
    }

    // ============================== 详情 ==============================

    override fun animeDetailsRequest(anime: SAnime): Request = GET(anime.url, headers)

    override fun animeDetailsParse(response: Response): SAnime {
        val id = idOf(response.request.url.toString())
        return toAnime(fetchObject("$API/work/$id"))
    }

    private fun toAnime(obj: JSONObject): SAnime {
        val numericId = obj.optInt("id")
        val rj = obj.optString("source_id").ifBlank { "RJ$numericId" }
        val tags = obj.optJSONArray("tags")?.let { arr ->
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() } }
        }.orEmpty()
        return SAnime.create().apply {
            url = "$baseUrl/work/$rj"
            title = obj.optString("title").ifBlank { rj }
            thumbnail_url = obj.optString("mainCoverUrl").ifBlank { obj.optString("samCoverUrl") }
            author = obj.optString("name").ifBlank { obj.optJSONObject("circle")?.optString("name").orEmpty() }
            artist = vasOf(obj).joinToString(", ").takeIf { it.isNotBlank() }
            status = SAnime.UNKNOWN
            genre = tags.joinToString(", ")
            description = describe(obj, rj, tags)
        }
    }

    private fun describe(obj: JSONObject, rj: String, tags: List<String>): String {
        val sb = StringBuilder()
        sb.append(rj).append(" · ").append(obj.optString("source_type").ifBlank { "DLSITE" })
        if (obj.optBoolean("nsfw")) sb.append(" · R18")
        sb.append("\n")
        val circle = obj.optJSONObject("circle")?.optString("name").orEmpty().ifBlank { obj.optString("name") }
        if (circle.isNotBlank()) sb.append("社团：").append(circle).append("\n")
        val vas = vasOf(obj)
        if (vas.isNotEmpty()) sb.append("声优：").append(vas.joinToString(" / ")).append("\n")
        val duration = obj.optInt("duration", 0)
        if (duration > 0) sb.append("时长：").append(hms(duration)).append("\n")
        val dl = obj.optLong("dl_count", 0L)
        val rate = obj.optDouble("rate_average_2dp", 0.0)
        val rateCount = obj.optInt("rate_count", 0)
        sb.append("销量：").append(countOf(dl))
        if (rate > 0) sb.append(" · 评分 ").append(rate).append("（").append(countOf(rateCount.toLong())).append(" 人）")
        sb.append("\n")
        obj.optString("release").takeIf { it.isNotBlank() }?.let { sb.append("发布：").append(it).append("\n") }
        sb.append("字幕：").append(if (obj.optBoolean("has_subtitle")) "有" else "无").append("\n")
        if (tags.isNotEmpty()) sb.append("标签：").append(tags.joinToString(" / ")).append("\n")
        val editions = obj.optJSONArray("language_editions")
        if (editions != null && editions.length() > 0) {
            val langs = (0 until editions.length()).mapNotNull { i ->
                editions.optJSONObject(i)?.optString("lang")?.takeIf { it.isNotBlank() }
            }
            if (langs.isNotEmpty()) sb.append("语言版本：").append(langs.joinToString(" / ")).append("\n")
        }
        sb.append("\n网页：").append("$baseUrl/work/").append(rj).append("\n")
        obj.optString("source_url").takeIf { it.isNotBlank() }?.let { sb.append(it) }
        return sb.toString().trim()
    }

    // ============================== 音轨 ==============================

    override fun episodeListRequest(anime: SAnime): Request =
        GET("$API/tracks/${idOf(anime.url)}", headers)

    override fun episodeListParse(response: Response): List<SEpisode> {
        val arr = JSONArray(response.body.string())
        val flat = ArrayList<Pair<String, String>>()
        flatten(arr, "", flat)
        if (flat.isEmpty()) throw Exception("ASMR.one：这个作品没有可播放的音轨")
        return flat.mapIndexed { index, pair ->
            SEpisode.create().apply {
                name = pair.first
                url = pair.second
                episode_number = (index + 1).toFloat()
            }
        }.sortedByDescending { it.episode_number }
    }

    /** 音轨是树：folder(mp3) → audio(Tr1.mp3)。只收 audio，带上文件夹名前缀。 */
    private fun flatten(arr: JSONArray, prefix: String, out: MutableList<Pair<String, String>>) {
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            when (item.optString("type")) {
                "folder" -> {
                    val children = item.optJSONArray("children") ?: continue
                    flatten(children, item.optString("title"), out)
                }
                "audio" -> {
                    val url = item.optString("mediaStreamUrl")
                    if (url.isBlank()) continue
                    val title = item.optString("title")
                    out.add((if (prefix.isBlank()) title else "$prefix / $title") to url)
                }
                else -> Unit
            }
        }
    }

    // ============================== 播放 ==============================

    override fun seasonListRequest(anime: SAnime): Request =
        throw UnsupportedOperationException("ASMR.one：没有分季")

    override fun seasonListParse(response: Response): List<SAnime> = emptyList()

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> = listOf(
        Hoster(hosterName = "ASMR.one", hosterUrl = episode.url),
    )

    override fun hosterListParse(response: Response): List<Hoster> =
        throw UnsupportedOperationException("ASMR.one：音轨直链不需要二次解析")

    override fun videoListParse(response: Response, hoster: Hoster): List<Video> =
        throw UnsupportedOperationException("ASMR.one：音轨直链不需要二次解析")

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        if (url.isBlank()) throw Exception("ASMR.one：这条音轨没有地址")
        return listOf(Video(videoUrl = url, videoTitle = titleOf(url), headers = mediaHeaders()))
    }

    // ============================== 工具 ==============================

    private fun mediaHeaders(): Headers = headers.newBuilder()
        .set("Referer", "$baseUrl/")
        .set("Accept", "*/*")
        .build()

    private fun fetchObject(url: String): JSONObject {
        val request = Request.Builder().url(url).headers(headers).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw Exception("ASMR.one：接口 ${response.code}")
            return JSONObject(response.body.string())
        }
    }

    private fun vasOf(obj: JSONObject): List<String> {
        val arr = obj.optJSONArray("vas") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() }
        }
    }

    private fun idOf(url: String): String {
        Regex("""RJ0*(\d+)""").find(url)?.let { return it.groupValues[1] }
        Regex("""(\d{3,})""").find(url)?.let { return it.groupValues[1] }
        throw Exception("ASMR.one：看不懂这个作品地址")
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun titleOf(url: String): String =
        url.substringAfterLast('/').substringBefore('?').ifBlank { "音轨" }

    private fun hms(seconds: Int): String {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%d:%02d", m, s)
        }
    }

    private fun countOf(n: Long): String = when {
        n >= 100_000_000L -> String.format(Locale.US, "%.1f亿", n / 100_000_000.0)
        n >= 10_000L -> String.format(Locale.US, "%.1f万", n / 10_000.0)
        else -> n.toString()
    }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Accept", "application/json, text/plain, */*")
        .add("Referer", "$baseUrl/")
        .add("Origin", baseUrl)

    companion object {
        private const val API = "https://api.asmr.one/api"

        private val ORDER_NAMES = arrayOf("销量最多", "最新发布", "评分最高", "随机")
        private val ORDER_VALUES = arrayOf("dl_count", "release", "rate_average_2dp", "random")
    }
}
