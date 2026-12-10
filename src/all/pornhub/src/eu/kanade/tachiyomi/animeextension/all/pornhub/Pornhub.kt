package eu.kanade.tachiyomi.animeextension.all.pornhub

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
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
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.utils.bodyString
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.useAsJsoup
import okhttp3.Headers
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

@Source
abstract class Pornhub : AnimeHttpSource(), ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("Cookie", AGE_COOKIES)
        .set("Referer", "$baseUrl/")
        .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")

    private val videoHeaders: Headers by lazy {
        Headers.Builder()
            .set("Referer", "$baseUrl/")
            .set("User-Agent", headers["User-Agent"] ?: "")
            .build()
    }

    // ============================== Catalogue ==============================

    override fun popularAnimeRequest(page: Int): Request =
        GET("$baseUrl/video?o=ht&page=$page", headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseList(response)

    override fun latestUpdatesRequest(page: Int): Request =
        GET("$baseUrl/video?o=cm&page=$page", headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseList(response)

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val sortKey = (filters.find { it is SortFilter } as? SortFilter)
            ?.let { SORT_KEYS.getOrNull(it.state) }
            .orEmpty()
        val sortParam = if (sortKey.isBlank()) "" else "&o=$sortKey"
        return if (query.isBlank()) {
            GET("$baseUrl/video?page=$page$sortParam", headers)
        } else {
            val encoded = URLEncoder.encode(query, "UTF-8")
            GET("$baseUrl/video/search?search=$encoded&page=$page$sortParam", headers)
        }
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseList(response)

    // Promoted cards are repeated on every result page, so remember what has already been
    // shown and drop repeats instead of appending the same videos page after page.
    private val seenViewKeys = HashSet<String>()

    private fun parseList(response: Response): AnimesPage {
        val document = response.useAsJsoup()
        val page = response.request.url.queryParameter("page")?.toIntOrNull() ?: 1
        if (page <= 1) seenViewKeys.clear()
        val animes = ArrayList<SAnime>()
        document.select("a.linkVideoThumb").forEach { anchor ->
            val viewkey = viewKeyOf(anchor.attr("href"))
            if (viewkey.isNullOrBlank() || !seenViewKeys.add(viewkey)) return@forEach
            val img = anchor.selectFirst("img")
            animes.add(
                SAnime.create().apply {
                    url = "/view_video.php?viewkey=$viewkey"
                    title = anchor.attr("title").ifBlank { viewkey }
                    thumbnail_url = img?.let {
                        it.attr("data-src").ifBlank { it.attr("src") }
                    }?.ifBlank { null }
                    status = SAnime.COMPLETED
                },
            )
        }
        return AnimesPage(animes, animes.isNotEmpty())
    }

    // ============================== Details ==============================

    override fun animeDetailsRequest(anime: SAnime): Request =
        GET("$baseUrl${anime.url}", headers)

    override fun animeDetailsParse(response: Response): SAnime {
        val document = response.useAsJsoup()
        return SAnime.create().apply {
            url = response.request.url.toString()
                .let { path -> Regex("/view_video\\.php\\?viewkey=[^&]+").find(path)?.value }
                ?: "/"
            title = document.selectFirst("meta[property=og:title]")?.attr("content")
                ?: document.selectFirst("h1.title")?.text()
                ?: "Pornhub video"
            description = document.selectFirst("meta[property=og:description]")?.attr("content")
            thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")
            // `.from` is the single "From: <uploader>" block of the current video.
            // `.videoUploaderBlock` also appears on every related-video card, so don't use it.
            author = document.selectFirst("div.from .usernameWrap a")?.text()?.trim()?.ifBlank { null }
            genre = tagNames(document)
            status = SAnime.COMPLETED
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request =
        GET("$baseUrl${anime.url}", headers)

    override fun episodeListParse(response: Response): List<SEpisode> {
        val viewkey = viewKeyOf(response.request.url.toString()) ?: return emptyList()
        return listOf(
            SEpisode.create().apply {
                url = "/view_video.php?viewkey=$viewkey"
                name = "Video"
                episode_number = 1f
                date_upload = System.currentTimeMillis()
            },
        )
    }

    override fun seasonListRequest(anime: SAnime): Request =
        throw UnsupportedOperationException("Pornhub has no seasons")

    override fun seasonListParse(response: Response): List<SAnime> = emptyList()

    // ============================== Videos ==============================

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> = listOf(
        Hoster(
            hosterUrl = viewKeyOf(episode.url).orEmpty(),
            hosterName = "Pornhub",
        ),
    )

    override fun hosterListParse(response: Response): List<Hoster> =
        throw UnsupportedOperationException("Pornhub uses a direct page flow")

    override fun videoListParse(response: Response, hoster: Hoster): List<Video> =
        throw UnsupportedOperationException("Pornhub uses a direct page flow")

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val viewkey = hoster.hosterUrl.substringAfterLast('/')
        val pageResponse = client.newCall(GET("$baseUrl/view_video.php?viewkey=$viewkey", headers))
            .awaitSuccess()
        val finalUrl = pageResponse.request.url.toString()
        if (!finalUrl.contains("viewkey=$viewkey")) {
            pageResponse.close()
            throw Exception("Pornhub: 视频已删除或需要登录（Premium）")
        }

        val page = pageResponse.bodyString()
        val flashvars = extractFlashvars(page)
            ?: throw Exception("Pornhub: 页面里找不到播放数据，可能被地区限制或被要求登录")

        val root = JSONObject(flashvars)
        if (root.optBoolean("video_unavailable", false)) {
            throw Exception("Pornhub: 该视频不可用")
        }

        val videos = ArrayList<Video>()
        val definitions = root.optJSONArray("mediaDefinitions") ?: JSONArray()

        for (i in 0 until definitions.length()) {
            val definition = definitions.optJSONObject(i) ?: continue
            val url = definition.optString("videoUrl")
            if (url.isBlank()) continue

            if (url.contains("/video/get_media")) {
                videos.addAll(resolveMp4(url))
                continue
            }

            val quality = definition.opt("quality")
                .toString()
                .toIntOrNull() ?: 0
            val isHls = definition.optString("format").equals("hls", true) ||
                url.contains(".m3u8")
            val title = when {
                quality <= 0 -> if (isHls) "HLS" else "default"
                isHls -> "${quality}p (HLS)"
                else -> "${quality}p"
            }
            videos.add(
                Video(
                    videoUrl = url,
                    videoTitle = title,
                    resolution = quality,
                    headers = videoHeaders,
                ),
            )
        }

        if (videos.isEmpty()) {
            throw Exception("Pornhub: 没有解析到可播放的清晰度")
        }
        return videos.sortedForUser()
    }

    private suspend fun resolveMp4(getMediaUrl: String): List<Video> {
        val response = client.newCall(
            GET(
                getMediaUrl,
                headers.newBuilder()
                    .set("X-Requested-With", "XMLHttpRequest")
                    .set("Accept", "application/json")
                    .build(),
            ),
        ).awaitSuccess()

        val body = response.use { it.bodyString() }
        val array = runCatching { JSONArray(body) }.getOrNull() ?: return emptyList()
        val videos = ArrayList<Video>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val url = item.optString("videoUrl")
            if (url.isBlank()) continue
            val quality = item.opt("quality").toString().toIntOrNull() ?: 0
            videos.add(
                Video(
                    videoUrl = url,
                    videoTitle = if (quality > 0) "${quality}p" else "mp4",
                    resolution = quality,
                    headers = videoHeaders,
                ),
            )
        }
        return videos
    }

    private fun List<Video>.sortedForUser(): List<Video> {
        val preferred = preferences.getString("preferred_quality", "") ?: ""
        val preferMp4 = preferences.getBoolean("prefer_mp4", true)
        var sorted = distinctBy { it.videoUrl }.sortedByDescending { it.resolution ?: 0 }
        if (preferMp4) {
            sorted = sorted.sortedBy { it.videoTitle.contains("HLS") }
        }
        if (preferred.isNotBlank()) {
            val index = sorted.indexOfFirst { it.videoTitle.startsWith(preferred) }
            if (index > 0) sorted = listOf(sorted[index]) + sorted.filterIndexed { i, _ -> i != index }
        }
        return sorted
    }

    // ============================== Filters ==============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("搜索或浏览时的排序"),
        SortFilter("Sort", SORT_LABELS),
    )

    internal class SortFilter(name: String, labels: Array<String>) :
        AnimeFilter.Select<String>(name, labels)

    // ============================== Preferences ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = "preferred_quality"
            title = "优先画质"
            entries = arrayOf("不指定", "1080p", "720p", "480p", "240p")
            entryValues = arrayOf("", "1080p", "720p", "480p", "240p")
            setDefaultValue("")
            summary = "%s"
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = "prefer_mp4"
            title = "优先直接播放 mp4"
            summary = "关闭后按画质排序，HLS 与 mp4 混合排列"
            setDefaultValue(true)
        }.also(screen::addPreference)
    }

    // ============================== Helpers ==============================

    /**
     * Tags live in `div.tagsWrapper`, categories in `div.categoriesWrapper`. Matching every
     * `a[href*="/video?c="]` also picks up the nav menu and the "related categories" chips whose
     * text carries a "50,413 Videos" suffix, so stay inside the video info rows and strip counts.
     */
    private fun tagNames(document: org.jsoup.nodes.Document): String? {
        val names = document.select("div.categoriesWrapper a, div.tagsWrapper a")
            .map { it.text().trim() }
            .map { it.replace(COUNT_SUFFIX, "").trim() }
            .filter { it.isNotBlank() }
            .distinct()
        return names.takeIf { it.isNotEmpty() }?.joinToString(", ")
    }

    private fun viewKeyOf(url: String): String? = runCatching {
        Regex("viewkey=([A-Za-z0-9]+)").find(url)?.groupValues?.get(1)
    }.getOrNull()

    /**
     * The player config is inlined as `var flashvars_123456 = {...};`. The JSON contains
     * nested objects and strings with braces, so match the closing brace by hand.
     */
    private fun extractFlashvars(html: String): String? {
        var index = html.indexOf("flashvars_")
        while (index >= 0) {
            val brace = html.indexOf('{', index)
            if (brace >= 0) {
                val end = matchClosingBrace(html, brace)
                if (end > brace) return html.substring(brace, end + 1)
            }
            index = html.indexOf("flashvars_", index + 1)
        }
        return null
    }

    private fun matchClosingBrace(text: String, start: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return i
                    }
                }
            }
        }
        return -1
    }

    companion object {
        private val COUNT_SUFFIX = Regex("""\s*[\d,.]+\s*Videos?\s*$""", RegexOption.IGNORE_CASE)

        private const val AGE_COOKIES =
            "age_verified=1; accessAgeDisclaimerPH=1; accessAgeDisclaimerUK=1; accessPH=1; platform=pc"

        private val SORT_KEYS = arrayOf("", "ht", "cm", "tr", "mv")
        private val SORT_LABELS = arrayOf(
            "Relevance (search)",
            "Hottest",
            "Newest",
            "Top rated",
            "Most viewed",
        )
    }
}
