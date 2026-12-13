package eu.kanade.tachiyomi.animeextension.all.asmrone

import android.text.InputType
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import keiyoushi.annotation.Source
import keiyoushi.utils.addEditTextPreference
import keiyoushi.utils.delegate
import keiyoushi.utils.getPreferencesLazy
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import kotlin.random.Random

/**
 * asmr.one（ASMR 音声站，内容来自 DLsite / 同人音声）。
 *
 * 全部走公开接口：
 *  - 列表：`/api/works`
 *  - 搜索：`/api/search/{关键词}`（标题、标签、声优都能命中）
 *  - 详情：`/api/work/{id}`
 *  - 音轨：`/api/tracks/{id}`，每条自带 `mediaStreamUrl` 直链（支持 Range）
 *  - 收藏：`/api/review`（需要登录态，设置里填账号密码或 Token）
 *
 * 注意：asmr.one 的网页被 Cloudflare 挡着，所以详情请求走 API，
 * 「在浏览器打开」才用网页地址；接口本身不需要登录也能读。
 */
@Source
class AsmrOne(
    override val lang: String,
    override val id: Long,
) : AnimeHttpSource(), ConfigurableAnimeSource {

    override val name = "ASMR.one"
    override val baseUrl = "https://asmr.one"
    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private var tokenPref by preferences.delegate(PREF_TOKEN, "")
    private val userPref by preferences.delegate(PREF_USER, "")
    private val passPref by preferences.delegate(PREF_PASS, "")

    // ============================== 设置 ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addEditTextPreference(
            key = PREF_USER,
            default = "",
            title = "asmr.one 账号",
            summary = "只在用「我的收藏」时才会用到，不填也能看列表",
            inputType = InputType.TYPE_CLASS_TEXT,
        )
        screen.addEditTextPreference(
            key = PREF_PASS,
            default = "",
            title = "asmr.one 密码",
            summary = "只保存在本机插件设置里；登录成功后会缓存 Token",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        )
        screen.addEditTextPreference(
            key = PREF_TOKEN,
            default = "",
            title = "Token（可选）",
            summary = "有就直接用，比账号密码优先；登录成功会自动写进来",
            inputType = InputType.TYPE_CLASS_TEXT,
        )
        screen.addPreference(
            Preference(screen.context).apply {
                title = "清除已缓存的 Token"
                summary = "换账号或登录失效时点一下"
                setOnPreferenceClickListener {
                    tokenPref = ""
                    true
                }
            },
        )
    }

    private fun loginToken(): String {
        tokenPref.takeIf { it.isNotBlank() }?.let { return it }
        val user = userPref.trim()
        val pass = passPref
        if (user.isEmpty() || pass.isEmpty()) {
            throw Exception("「我的收藏」要先登录：到插件设置里填 asmr.one 账号密码，或直接粘贴 Token")
        }
        val payload = JSONObject().put("name", user).put("password", pass).toString()
        val request = Request.Builder()
            .url("$API/auth/me")
            .post(payload.toRequestBody(JSON_MEDIA))
            .headers(headers)
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw Exception("ASMR.one 登录失败（${response.code}），账号或密码不对")
            }
            val token = JSONObject(response.body.string()).optString("token")
            if (token.isBlank()) throw Exception("ASMR.one 登录成功但没拿到 Token")
            tokenPref = token
            return token
        }
    }

    // ============================== 列表 ==============================

    override fun popularAnimeRequest(page: Int): Request =
        GET(worksUrl(page, "dl_count", false), headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseList(response)

    override fun latestUpdatesRequest(page: Int): Request =
        GET(worksUrl(page, "release", false), headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseList(response)

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val order = ORDER_VALUES.getOrNull((filters[0] as AnimeFilter.Select<*>).state).orEmpty()
        val subtitle = (filters[1] as AnimeFilter.Select<*>).state == 1
        val favorites = (filters[2] as AnimeFilter.Select<*>).state == 1
        if (favorites) {
            val token = loginToken()
            return Request.Builder()
                .url("$API/review?order=$order&sort=desc&page=$page")
                .headers(headers.newBuilder().set("Authorization", "Bearer $token").build())
                .build()
        }
        return if (query.isBlank()) {
            GET(worksUrl(page, order, subtitle), headers)
        } else {
            GET(searchUrl(query, page, subtitle), headers)
        }
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        if (response.code == 401) {
            tokenPref = ""
            throw Exception("收藏列表需要登录：请在插件设置里填 asmr.one 账号密码或 Token")
        }
        return parseList(response)
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        OrderFilter(),
        SubtitleFilter(),
        ScopeFilter(),
    )

    private class OrderFilter : AnimeFilter.Select<String>("排序", ORDER_NAMES)

    private class SubtitleFilter : AnimeFilter.Select<String>("字幕", arrayOf("全部", "只有带字幕"))

    private class ScopeFilter : AnimeFilter.Select<String>("范围", arrayOf("全部作品", "我的收藏"))

    private fun worksUrl(page: Int, order: String, subtitle: Boolean): String = buildString {
        append(API).append("/works?order=").append(order)
        append("&sort=desc&page=").append(page).append("&pageSize=").append(PAGE_SIZE)
        append("&subtitle=").append(if (subtitle) "1" else "0")
        if (order == "random") append("&seed=").append(Random.nextInt(1, 100_000))
    }

    private fun searchUrl(query: String, page: Int, subtitle: Boolean): String = buildString {
        append(API).append("/search/").append(enc(query))
        append("?page=").append(page).append("&pageSize=").append(PAGE_SIZE)
        append("&subtitle=").append(if (subtitle) "1" else "0")
    }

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
        val pageSize = pagination?.optInt("pageSize", PAGE_SIZE) ?: PAGE_SIZE
        val current = pagination?.optInt("currentPage", 1) ?: 1
        val hasNext = total > 0 && current * pageSize < total
        return AnimesPage(list, hasNext)
    }

    // ============================== 详情 ==============================

    override fun animeDetailsRequest(anime: SAnime): Request =
        GET("$API/work/${idOf(anime.url)}", headers)

    override fun animeDetailsParse(response: Response): SAnime =
        toAnime(JSONObject(response.body.string()))

    /** 「在浏览器打开」用真正的网页地址，而不是接口 JSON。 */
    override fun getAnimeUrl(anime: SAnime): String = anime.url

    private fun toAnime(obj: JSONObject): SAnime {
        val numericId = obj.optInt("id")
        val rj = obj.optString("source_id").ifBlank { "RJ$numericId" }
        val tags = obj.optJSONArray("tags")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() }
            }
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
        sb.append("\n网页：").append(baseUrl).append("/work/").append(rj).append("\n")
        sb.append("按标签/社团搜：把标签名或社团名丢进搜索框就行。")
        obj.optString("source_url").takeIf { it.isNotBlank() }?.let { sb.append("\n").append(it) }
        return sb.toString().trim()
    }

    // ============================== 音轨 ==============================

    override fun episodeListRequest(anime: SAnime): Request =
        GET("$API/tracks/${idOf(anime.url)}", headers)

    override fun episodeListParse(response: Response): List<SEpisode> {
        val arr = JSONArray(response.body.string())
        val flat = ArrayList<AudioTrack>()
        flatten(arr, "", flat)
        if (flat.isEmpty()) throw Exception("ASMR.one：这个作品没有可播放的音轨")
        return flat.mapIndexed { index, t ->
            SEpisode.create().apply {
                name = if (t.subtitle.isNullOrBlank()) t.name else "${t.name} · 字幕"
                url = if (t.subtitle.isNullOrBlank()) t.audio else "${t.audio}|${t.subtitle}"
                episode_number = (index + 1).toFloat()
            }
        }.sortedByDescending { it.episode_number }
    }

    private class AudioTrack(val name: String, val audio: String, val subtitle: String?)

    /**
     * 音轨是一棵目录树：folder(MP3/WAV) → audio(Tr1.mp3)，紧跟着同名 text(Tr1.mp3.vtt) 字幕。
     * 先把同层的 text 收进 map，再配给对应的 audio。
     */
    private fun flatten(arr: JSONArray, prefix: String, out: MutableList<AudioTrack>) {
        val subtitles = HashMap<String, String>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (item.optString("type") != "text") continue
            val name = item.optString("title")
            if (!name.endsWith(".vtt", ignoreCase = true)) continue
            val url = item.optString("mediaDownloadUrl").ifBlank { item.optString("mediaStreamUrl") }
            if (url.isNotBlank()) subtitles[name] = url
        }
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
                    val sub = subtitles["$title.vtt"] ?: subtitles[title.substringBeforeLast('.') + ".vtt"]
                    out.add(AudioTrack(if (prefix.isBlank()) title else "$prefix / $title", url, sub))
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
        val raw = hoster.hosterUrl
        if (raw.isBlank()) throw Exception("ASMR.one：这条音轨没有地址")
        val audio = raw.substringBefore('|')
        val subtitle = raw.substringAfter('|', "")
        val tracks = if (subtitle.isBlank()) {
            emptyList()
        } else {
            listOf(Track(url = subtitle, lang = "zh"))
        }
        return listOf(
            Video(
                videoUrl = audio,
                videoTitle = titleOf(audio),
                headers = mediaHeaders(),
                subtitleTracks = tracks,
            ),
        )
    }

    // ============================== 工具 ==============================

    private fun mediaHeaders(): Headers = headers.newBuilder()
        .set("Referer", "$baseUrl/")
        .set("Accept", "*/*")
        .build()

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

    companion object {
        private const val API = "https://api.asmr.one/api"
        private const val PAGE_SIZE = 20
        private const val PREF_TOKEN = "token"
        private const val PREF_USER = "user"
        private const val PREF_PASS = "pass"

        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        private val ORDER_NAMES = arrayOf("销量最多", "最新发布", "评分最高", "随机")
        private val ORDER_VALUES = arrayOf("dl_count", "release", "rate_average_2dp", "random")
    }
}
