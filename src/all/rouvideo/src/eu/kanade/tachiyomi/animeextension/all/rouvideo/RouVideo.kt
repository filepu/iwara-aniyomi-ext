package eu.kanade.tachiyomi.animeextension.all.rouvideo

import android.util.Base64
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.utils.AnimeHttpLegacySource
import okhttp3.Headers
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.json.JSONObject
import java.net.URLEncoder

@Source
abstract class RouVideo : AnimeHttpLegacySource() {

    override val supportsLatest: Boolean = true

    private val videoHeaders: Headers by lazy {
        headers.newBuilder()
            .set("Referer", "$baseUrl/")
            .set("Origin", baseUrl)
            .build()
    }

    // ============================== Catalogue ==============================

    override fun popularAnimeRequest(page: Int): Request =
        GET("$baseUrl/v?order=trending&page=$page", headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseList(response)

    override fun latestUpdatesRequest(page: Int): Request =
        GET("$baseUrl/v?order=createdAt&page=$page", headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseList(response)

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request =
        if (query.isBlank()) {
            latestUpdatesRequest(page)
        } else {
            GET("$baseUrl/search?q=${URLEncoder.encode(query, "UTF-8")}&page=$page", headers)
        }

    override fun searchAnimeParse(response: Response): AnimesPage = parseList(response)

    private fun parseList(response: Response): AnimesPage {
        val document = response.asJsoup()
        val seen = HashSet<String>()
        val animes = ArrayList<SAnime>()
        document.select("""a[href^="/v/"]""").forEach { anchor ->
            val href = anchor.attr("href").substringBefore('?')
            if (!href.startsWith("/v/") || !seen.add(href)) return@forEach
            val img = anchor.selectFirst("img")
            animes.add(
                SAnime.create().apply {
                    url = href
                    title = img?.attr("alt")?.ifBlank { null }
                        ?: anchor.text().ifBlank { href.substringAfterLast('/') }
                    thumbnail_url = img?.attr("src")?.ifBlank { null }
                    status = SAnime.COMPLETED
                },
            )
        }
        return AnimesPage(animes, animes.size >= PAGE_SIZE)
    }

    // ============================== Details ==============================

    override fun getAnimeUrl(anime: SAnime): String = baseUrl + anime.url

    override fun animeDetailsRequest(anime: SAnime): Request = GET(getAnimeUrl(anime), headers)

    override fun animeDetailsParse(response: Response): SAnime {
        val document = response.asJsoup()
        return SAnime.create().apply {
            url = response.request.url.encodedPath
            title = document.selectFirst("h1")?.text()?.trim()?.ifBlank { null }
                ?: document.selectFirst("meta[property=og:title]")?.attr("content")
                    ?.substringBefore(" - 肉視頻")
                    .orEmpty()
            thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")
            genre = tagNames(document)
            status = SAnime.COMPLETED
        }
    }

    private val tagRegex = Regex("""tag_names:${'$'}R\[\d+]=\[([^]]*)]""")

    private fun tagNames(document: Document): String? {
        val raw = tagRegex.find(document.html())?.groupValues?.get(1) ?: return null
        return Regex("\"([^\"]+)\"")
            .findAll(raw)
            .map { it.groupValues[1] }
            .joinToString(", ")
            .ifBlank { null }
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request = animeDetailsRequest(anime)

    override fun episodeListParse(response: Response): List<SEpisode> {
        val id = response.request.url.pathSegments.lastOrNull()?.takeIf { it.isNotBlank() }
            ?: return emptyList()
        return listOf(
            SEpisode.create().apply {
                url = "/v/$id"
                name = "Video"
                episode_number = 1f
                date_upload = System.currentTimeMillis()
            },
        )
    }

    override fun getEpisodeUrl(episode: SEpisode): String = baseUrl + episode.url

    // ============================== Videos ==============================

    override fun videoListRequest(episode: SEpisode): Request = GET(getEpisodeUrl(episode), headers)

    override fun videoListParse(response: Response): List<Video> {
        val page = response.body.string()
        val match = EV_REGEX.find(page)
            ?: throw Exception("肉視頻：页面结构已变化，暂时拿不到播放地址")
        val decoded = decodePlayback(match.groupValues[1], match.groupValues[2].toInt())
        val url = runCatching { JSONObject(decoded).optString("videoUrl") }.getOrNull().orEmpty()
        if (url.isBlank()) throw Exception("肉視頻：播放地址解析失败")

        val absolute = if (url.startsWith("http")) url else baseUrl + url
        return listOf(
            Video(
                videoUrl = absolute,
                videoTitle = "HLS（站点加密流，可能无法播放）",
                headers = videoHeaders,
            ),
        )
    }

    /**
     * The site hides its playlist behind base64 + per-byte shift:
     * `atob(d)` then subtract `k` from every char code, which yields
     * `{"videoUrl":"/api/hls/<id>","thumbVTTUrl":"…"}`.
     */
    private fun decodePlayback(data: String, shift: Int): String {
        val raw = Base64.decode(data, Base64.DEFAULT)
        val bytes = ByteArray(raw.size) { i -> ((raw[i].toInt() - shift) and 0xFF).toByte() }
        return String(bytes, Charsets.UTF_8)
    }

    companion object {
        private const val PAGE_SIZE = 26
        private val EV_REGEX = Regex("""ev:${'$'}R\[\d+]=\{d:"([^"]+)",k:(\d+)}""")
    }
}
