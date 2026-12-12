package eu.kanade.tachiyomi.animeextension.all.rouvideo2

import android.content.ContentValues
import android.os.Build
import android.provider.MediaStore
import android.util.Base64
import aniyomi.lib.m3u8server.M3u8ServerManager
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.utils.applicationContext
import okhttp3.Headers
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import org.jsoup.nodes.Document
import java.net.URLEncoder

/**
 * rou.video (肉視頻).
 *
 * Two quirks shape this source:
 *  1. the playback block on a video page is base64 + per-byte shifted JSON that only
 *     points at `/api/hls/<id>`, which in turn redirects to a signed CDN copy;
 *  2. that CDN does not serve HLS directly. The playlist and every segment are delivered
 *     as a PNG file with the real payload in a `roUd` chunk (deflate-compressed), so a
 *     normal player only ever sees `image/png`.
 *
 * The bundled m3u8 server unwraps that container and re-serves clean MPEG-TS on localhost.
 */
@Source
abstract class RouVideo : AnimeHttpSource() {

    init {
        dumpBootFlag("ctor")
    }

    override val supportsLatest: Boolean = true

    private val m3u8Server by lazy { M3u8ServerManager(client) }

    private val videoHeaders: Headers
        get() = headers.newBuilder()
            .set("Referer", "$baseUrl/")
            .set("Origin", baseUrl)
            .build()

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
            if (!href.startsWith("/v/") || href.endsWith("/edit") || !seen.add(href)) return@forEach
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
        val text = document.text()
        return SAnime.create().apply {
            url = response.request.url.encodedPath
            title = document.selectFirst("h1")?.text()?.trim()?.ifBlank { null }
                ?: document.selectFirst("meta[property=og:title]")?.attr("content")
                    ?.substringBefore(" - 肉視頻")
                    .orEmpty()
            thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")
            genre = tagNames(document)
            description = buildDescription(text)
            status = SAnime.COMPLETED
        }
    }

    private fun buildDescription(pageText: String): String? {
        val parts = ArrayList<String>()
        VIEWS_REGEX.find(pageText)?.let { parts.add("观看：${it.groupValues[1].trim()} 次") }
        DURATION_REGEX.find(pageText)?.let { parts.add("时长：${it.value}") }
        CATEGORY_REGEX.find(pageText)?.let { parts.add("分类：${it.groupValues[1].trim()}") }
        return parts.takeIf { it.isNotEmpty() }?.joinToString("\n")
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

    override fun episodeListRequest(anime: SAnime): Request = GET(getAnimeUrl(anime), videoHeaders)

    override fun episodeListParse(response: Response): List<SEpisode> = listOf(
        SEpisode.create().apply {
            url = response.request.url.encodedPath
            name = "Video"
            episode_number = 1f
        },
    )

    override fun seasonListRequest(anime: SAnime): Request =
        throw UnsupportedOperationException("RouVideo has no seasons")

    override fun seasonListParse(response: Response): List<SAnime> = emptyList()

    // ============================== Videos ==============================

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> = listOf(
        Hoster(
            hosterName = "肉視頻",
            hosterUrl = episode.url,
        ),
    )

    // Unused: the flow is fully overridden by getHosterList / getVideoList.
    override fun hosterListParse(response: Response): List<Hoster> =
        throw UnsupportedOperationException("RouVideo uses a direct page flow")

    override fun videoListParse(response: Response, hoster: Hoster): List<Video> =
        throw UnsupportedOperationException("RouVideo uses a direct page flow")

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val page = client.newCall(GET(baseUrl + hoster.hosterUrl, videoHeaders))
            .awaitSuccess()
            .body
            .string()
        val match = EV_REGEX.find(page)
            ?: throw Exception("肉視頻：页面结构已变化，拿不到播放数据")
        val playback = JSONObject(decodePlayback(match.groupValues[1], match.groupValues[2].toInt()))
        val path = playback.optString("videoUrl").ifBlank {
            throw Exception("肉視頻：播放地址解析失败")
        }
        val endpoint = if (path.startsWith("http")) path else baseUrl + path

        // The site redirects to a signed CDN playlist; resolving it once gives both the
        // final URL and the only quality it publishes (e.g. "...-720/").
        val resolved = runCatching {
            client.newCall(GET(endpoint, videoHeaders)).execute().use { it.request.url.toString() }
        }.getOrDefault(endpoint)

        val quality = QUALITY_REGEX.find(resolved)?.groupValues?.get(1)?.let { "${it}p" } ?: "auto"
        val proxied = runCatching {
            m3u8Server.startServer()
            m3u8Server.processM3u8Url(resolved, "$baseUrl/", videoHeaders["User-Agent"])
        }.getOrNull()

        // If the proxy cannot start, hand the raw endpoint over anyway: some players
        // manage to decode the plain playlist on their own.
        val url = proxied ?: resolved
        val label = if (proxied != null) "HLS $quality" else "HLS $quality（直连，可能无声）"
        return listOf(Video(videoUrl = url, videoTitle = label, headers = videoHeaders))
    }

    /**
     * The page hides the playback JSON behind base64 plus a per-byte shift:
     * `atob(d)` and then subtract `k` from every char code.
     */
    private fun decodePlayback(data: String, shift: Int): String {
        val raw = Base64.decode(data, Base64.DEFAULT)
        val bytes = ByteArray(raw.size) { i -> ((raw[i].toInt() - shift) and 0xFF).toByte() }
        return String(bytes, Charsets.UTF_8)
    }

    companion object {
        init {
            dumpBootFlag("clinit-start")
        }

        private fun dumpBootFlag(stage: String) {
            runCatching {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return@runCatching
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, "rv-$stage.log")
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/DSH-Go")
                }
                val resolver = applicationContext.contentResolver
                resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)?.let { uri ->
                    resolver.openOutputStream(uri)?.use {
                        it.write("$stage ${System.currentTimeMillis()}\n".toByteArray())
                    }
                }
            }
        }

        private const val PAGE_SIZE = 26
        private val EV_REGEX = bootRegex("""ev:${'$'}R\[\d+]=\{d:"([^"]+)",k:(\d+)}""", "ev")
        private val QUALITY_REGEX = bootRegex("""-(\d{3,4})/index""", "quality")
        private val VIEWS_REGEX = bootRegex("""([\d,.]+\s*[萬万]?)\s*次觀看""", "views")
        private val DURATION_REGEX = bootRegex("""\d+分\d+秒|\d+:\d{2}""", "duration")
        private val CATEGORY_REGEX = bootRegex("""#\s*([^\s#]+)""", "category")
            .also { dumpBootFlag("clinit-done") }

        private fun bootRegex(pattern: String, tag: String): Regex = try {
            Regex(pattern)
        } catch (t: Throwable) {
            dumpBootFlag("clinit-fail-$tag-${t.javaClass.simpleName}")
            throw t
        }
    }
}
