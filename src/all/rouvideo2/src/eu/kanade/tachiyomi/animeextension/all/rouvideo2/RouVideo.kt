package eu.kanade.tachiyomi.animeextension.all.rouvideo2

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import aniyomi.lib.m3u8server.M3u8ServerManager
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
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

    override val supportsLatest: Boolean = true

    private val m3u8Server by lazy { M3u8ServerManager(client) }

    private val videoHeaders: Headers
        get() = headers.newBuilder()
            .set("Referer", "$baseUrl/")
            .set("Origin", baseUrl)
            .build()

    // ============================== Catalogue ==============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        CategoryFilter(),
        SortFilter(),
        TagFilter(),
    )

    override fun popularAnimeRequest(page: Int): Request =
        GET(listingUrl(filters = null, sort = SORT_VIEWS, page = page), headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseList(response)

    override fun latestUpdatesRequest(page: Int): Request =
        GET(listingUrl(filters = null, sort = SORT_NEW, page = page), headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseList(response)

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val tag = selectedTag(filters)
        val sort = sortOf(filters)
        return if (query.isBlank()) {
            GET(listingUrl(filters, sort, page), headers)
        } else {
            val params = buildString {
                append("q=").append(URLEncoder.encode(query, "UTF-8"))
                if (tag.isNotBlank()) append("&t=").append(URLEncoder.encode(tag, "UTF-8"))
                if (sort.searchSort.isNotBlank()) append("&sort=").append(sort.searchSort)
                append("&page=").append(page)
            }
            GET("$baseUrl/search?$params", headers)
        }
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseList(response)

    /**
     * A board is a tag page (`/t/<tag>`); "全部" keeps the plain video feed.
     * A tag typed into the text filter wins over the selected board.
     */
    private fun listingUrl(filters: AnimeFilterList?, sort: SortOption, page: Int): String {
        val tag = filters?.let(::selectedTag).orEmpty()
        return when {
            tag == BOARD_SERIES_ALL -> seriesUrl(tag = null, sort = sort, page = page)
            tag == BOARD_SERIES_AI -> seriesUrl(tag = SERIES_AI_TAG, sort = sort, page = page)
            tag.isBlank() -> "$baseUrl/v?order=${sort.videoOrder}&page=$page"
            else -> "$baseUrl/t/${URLEncoder.encode(tag, "UTF-8")}?order=${sort.videoOrder}&page=$page"
        }
    }

    /**
     * The series library takes three search params: `tag`, `s` (sort key: updated / hot /
     * likes / most, `updated` is implicit) and `page`. Sending `order=` there does nothing,
     * which is why the boards used to look frozen when changing the sort.
     */
    private fun seriesUrl(tag: String?, sort: SortOption, page: Int): String {
        val params = ArrayList<String>()
        if (!tag.isNullOrBlank()) params.add("tag=" + URLEncoder.encode(tag, "UTF-8"))
        if (sort.seriesSort.isNotBlank()) params.add("s=" + sort.seriesSort)
        params.add("page=$page")
        return "$baseUrl/series?" + params.joinToString("&")
    }

    private fun selectedTag(filters: AnimeFilterList): String {
        val custom = (filters.getOrNull(2) as? TagFilter)?.state?.trim().orEmpty()
        if (custom.isNotBlank()) return custom
        val category = filters.getOrNull(0) as? CategoryFilter ?: return ""
        return category.values[category.state].takeUnless { it == "全部" }.orEmpty()
    }

    private fun sortOf(filters: AnimeFilterList): SortOption {
        val index = (filters.getOrNull(1) as? SortFilter)?.state ?: 0
        return SORTS.getOrElse(index) { SORT_NEW }
    }

    private fun parseList(response: Response): AnimesPage {
        val document = response.asJsoup()
        val isSeries = response.request.url.encodedPath.startsWith("/series")
        val seen = HashSet<String>()
        val animes = ArrayList<SAnime>()
        val selector = if (isSeries) """a[href^="/s/"]""" else """a[href^="/v/"]"""
        document.select(selector).forEach { anchor ->
            val href = anchor.attr("href").substringBefore('?')
            val expected = if (isSeries) "/s/" else "/v/"
            if (!href.startsWith(expected) || href.endsWith("/edit") || !seen.add(href)) return@forEach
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
        val hasNext = if (isSeries) {
            animes.size >= SERIES_PAGE_SIZE || hasNextLink(document)
        } else {
            animes.size >= PAGE_SIZE
        }
        return AnimesPage(animes, hasNext)
    }

    private fun hasNextLink(document: Document): Boolean =
        document.select("""a[href*="page="]""").any { it.text().contains("下一頁") }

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
        document.select("""a[href^="/t/"]""")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .takeIf { it.isNotEmpty() }
            ?.let { return it.joinToString(", ") }

        val raw = tagRegex.find(document.html())?.groupValues?.get(1) ?: return null
        return Regex("\"([^\"]+)\"")
            .findAll(raw)
            .map { it.groupValues[1] }
            .joinToString(", ")
            .ifBlank { null }
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request {
        diag("episodeListRequest ${anime.url}")
        return GET(getAnimeUrl(anime), videoHeaders)
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val path = response.request.url.encodedPath
        if (!path.startsWith("/s/")) {
            return listOf(
                SEpisode.create().apply {
                    url = path
                    name = "Video"
                    episode_number = 1f
                },
            )
        }

        val episodes = response.asJsoup()
            .select("""a[href^="/v/"]""")
            .mapNotNull { anchor ->
                val number = EPISODE_REGEX.find(anchor.text())?.groupValues?.get(1)?.toIntOrNull()
                    ?: return@mapNotNull null
                SEpisode.create().apply {
                    url = anchor.attr("href").substringBefore('?')
                    name = "第 $number 集"
                    episode_number = number.toFloat()
                }
            }
            .distinctBy { it.url }
            .sortedBy { it.episode_number }

        if (episodes.isEmpty()) throw Exception("肉視頻：剧集页里找不到选集")
        return episodes
    }

    override fun seasonListRequest(anime: SAnime): Request =
        throw UnsupportedOperationException("RouVideo has no seasons")

    override fun seasonListParse(response: Response): List<SAnime> = emptyList()

    // ============================== Videos ==============================

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        diag("hoster ok url=${episode.url}")
        return listOf(
            Hoster(
                hosterName = "肉視頻",
                hosterUrl = episode.url,
            ),
        )
    }

    // Unused: the flow is fully overridden by getHosterList / getVideoList.
    override fun hosterListParse(response: Response): List<Hoster> =
        throw UnsupportedOperationException("RouVideo uses a direct page flow")

    override fun videoListParse(response: Response, hoster: Hoster): List<Video> =
        throw UnsupportedOperationException("RouVideo uses a direct page flow")

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val log = StringBuilder("getVideoList ${hoster.hosterUrl}\n")
        try {
            val page = client.newCall(GET(baseUrl + hoster.hosterUrl, videoHeaders))
                .awaitSuccess()
                .body
                .string()
            val (data, shift) = extractPlayback(page)
                ?: throw Exception("页面结构已变化，拿不到播放数据")
            val playback = JSONObject(decodePlayback(data, shift))
            val path = playback.optString("videoUrl").ifBlank {
                throw Exception("播放地址解析失败")
            }
            val endpoint = if (path.startsWith("http")) path else baseUrl + path

            // The site redirects to a signed CDN playlist; resolving it once gives both the
            // final URL and the only quality it publishes (e.g. "...-720/").
            val resolved = runCatching {
                client.newCall(GET(endpoint, videoHeaders)).execute().use { it.request.url.toString() }
            }.getOrDefault(endpoint)
            log.append("endpoint=").append(endpoint).append('\n')
            log.append("resolved=").append(resolved).append('\n')

            // What does the app's own HTTP client actually get for that playlist URL?
            val direct = runCatching {
                client.newCall(GET(resolved, videoHeaders)).execute().use { r ->
                    val bytes = r.body.bytes()
                    val head = unwrapPlaylist(bytes)
                    buildString {
                        append("code=").append(r.code)
                        append(" ct=").append(r.header("Content-Type"))
                        append(" enc=").append(r.header("Content-Encoding"))
                        append(" len=").append(bytes.size)
                        append(" hex=").append(bytes.take(8).joinToString(",") { (it.toInt() and 0xFF).toString(16) })
                        append(" unwrap=").append(head ?: "none")
                    }
                }
            }.getOrElse { "fetch err ${it.message}" }
            log.append("direct=").append(direct).append('\n')

            val quality = QUALITY_REGEX.find(resolved)?.groupValues?.get(1)?.let { "${it}p" } ?: "auto"

            val proxied = runCatching {
                m3u8Server.startServer()
                // The local server routes anything under `/m3u8`, so giving the URL a real
                // `.m3u8` leaf makes players that sniff by extension pick the HLS demuxer.
                m3u8Server.processM3u8Url(resolved, "$baseUrl/", videoHeaders["User-Agent"])
                    ?.replace("/m3u8?", "/m3u8/stream.m3u8?")
            }.getOrElse { e ->
                log.append("server fail: ").append(e).append('\n')
                null
            }
            log.append("proxied=").append(proxied).append('\n')
            if (proxied == null) throw Exception("本地代理启动失败")

            val problem = playlistProblem(proxied)
            log.append("probe=").append(problem ?: "ok").append('\n')
            if (problem != null) throw Exception(problem)

            log.append("done\n")
            diag(log.toString())
            return listOf(Video(videoUrl = proxied, videoTitle = "HLS $quality", headers = videoHeaders))
        } catch (e: Throwable) {
            log.append("ERROR ").append(e.javaClass.simpleName).append(": ").append(e.message).append('\n')
            diag(log.toString())
            throw e
        }
    }

    /**
     * Extensions have no Context, but they run inside the app process, so the application
     * instance is reachable through ActivityThread. The report lands in
     * `/sdcard/Download/DSH-Go/rv-diag.txt` for debugging playback on a real device.
     */
    private fun diag(text: String) {
        runCatching {
            val app = Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication")
                .invoke(null) as Context
            val resolver = app.contentResolver
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            resolver.delete(
                collection,
                "${MediaStore.Downloads.DISPLAY_NAME}=?",
                arrayOf("rv-diag.txt"),
            )
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, "rv-diag.txt")
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(
                    MediaStore.Downloads.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DOWNLOADS}/DSH-Go",
                )
            }
            val uri = resolver.insert(collection, values) ?: return@runCatching
            resolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
        }
    }

    /**
     * Mirrors the bundled PNG-wrapper decoding so the diagnostic can tell apart "the CDN
     * returned something else" from "the local proxy mangled it".
     */
    private fun unwrapPlaylist(data: ByteArray): String? {
        fun readInt(at: Int): Int =
            ((data[at].toInt() and 0xFF) shl 24) or
                ((data[at + 1].toInt() and 0xFF) shl 16) or
                ((data[at + 2].toInt() and 0xFF) shl 8) or
                (data[at + 3].toInt() and 0xFF)

        var pos = 8
        while (pos + 8 <= data.size) {
            val length = readInt(pos)
            if (length < 0 || pos + 12 + length > data.size) return null
            val type = readInt(pos + 4)
            if (type == 0x726F7564) {
                val at = pos + 8
                val payload = data.copyOfRange(at + 1, at + length)
                val text = runCatching {
                    if (data[at].toInt() and 1 != 0) {
                        val inflater = java.util.zip.Inflater()
                        inflater.setInput(payload)
                        val out = java.io.ByteArrayOutputStream(payload.size * 4)
                        val buf = ByteArray(16384)
                        while (!inflater.finished()) {
                            val n = inflater.inflate(buf)
                            if (n == 0) break
                            out.write(buf, 0, n)
                        }
                        inflater.end()
                        out.toByteArray().toString(Charsets.UTF_8)
                    } else {
                        payload.toString(Charsets.UTF_8)
                    }
                }.getOrNull() ?: return null
                val firstLine = text.trimStart().lineSequence().firstOrNull()?.take(60)
                return if (text.trimStart().startsWith("#EXTM3U")) "HLS[$firstLine]" else "notHLS[$firstLine]"
            }
            pos = pos + 12 + length
        }
        return null
    }

    /** Returns null when [url] answers with an HLS playlist, otherwise a short reason. */
    private fun playlistProblem(url: String): String? = runCatching {
        client.newCall(GET(url)).execute().use { response ->
            val body = response.body.string()
            when {
                !response.isSuccessful -> "HTTP ${response.code} ${body.take(120)}"
                !body.trimStart().startsWith("#EXTM3U") ->
                    "返回的不是 HLS（${response.header("Content-Type")}）：${body.take(120)}"
                else -> null
            }
        }
    }.getOrElse { it.message ?: it.javaClass.simpleName }

    /**
     * Pulls `{d:"<base64>",k:<shift>}` straight out of the page. Android's Pattern is strict
     * about the literal braces here, so this walks the string instead of using a regex.
     */
    private fun extractPlayback(page: String): Pair<String, Int>? {
        val marker = page.indexOf("ev:\$R[")
        if (marker < 0) return null
        val dataStart = page.indexOf("={d:\"", marker)
        if (dataStart < 0) return null
        val from = dataStart + 5
        val to = page.indexOf('"', from)
        if (to < 0) return null
        val kAt = page.indexOf("k:", to)
        if (kAt < 0) return null
        val kEnd = page.indexOf('}', kAt)
        if (kEnd < 0) return null
        val shift = page.substring(kAt + 2, kEnd).trim().toIntOrNull() ?: return null
        return page.substring(from, to) to shift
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

    private class CategoryFilter : AnimeFilter.Select<String>(
        "板块",
        arrayOf(
            "全部",
            "AI短劇（剧集）",
            "OnlyFans",
            "全部劇集",
            "自拍流出",
            "國產AV",
            "探花",
            "日本",
            "麻豆傳媒",
            "中文字幕",
            "巨乳",
            "人妻",
            "熟女",
            "NTR",
            "中出",
            "絲襪",
            "校園",
            "角色劇情",
            "職場",
            "糖心Vlog",
            "91製片廠",
        ),
    )

    /** 站点用三种排序键：影片列表是 `order`，剧集库是 `s`，搜索是 `sort`。 */
    private data class SortOption(
        val label: String,
        val videoOrder: String,
        val seriesSort: String,
        val searchSort: String,
    )

    private class SortFilter : AnimeFilter.Select<String>(
        "排序",
        arrayOf("最多观看", "最新", "最多喜欢"),
    )

    private class TagFilter : AnimeFilter.Text("自定义标签（留空则用上面选的板块）")

    companion object {
        private const val PAGE_SIZE = 26
        private const val SERIES_PAGE_SIZE = 26
        private const val BOARD_SERIES_ALL = "全部劇集"
        private const val BOARD_SERIES_AI = "AI短劇（剧集）"
        private const val SERIES_AI_TAG = "AI短劇"

        /** Index order matches [SortFilter]; the first entry is the default. */
        private val SORTS = listOf(
            SortOption("最多观看", videoOrder = "viewCount", seriesSort = "hot", searchSort = "viewCount:desc"),
            SortOption("最新", videoOrder = "createdAt", seriesSort = "", searchSort = ""),
            SortOption("最多喜欢", videoOrder = "likeCount", seriesSort = "likes", searchSort = "likeCount:desc"),
        )
        private val SORT_VIEWS = SORTS[0]
        private val SORT_NEW = SORTS[1]
        private val EPISODE_REGEX = Regex("""第\s*(\d+)\s*集""")
        private val QUALITY_REGEX = Regex("""-(\d{3,4})/index""")
        private val VIEWS_REGEX = Regex("""([\d,.]+\s*[萬万]?)\s*次觀看""")
        private val DURATION_REGEX = Regex("""\d+分\d+秒|\d+:\d{2}""")
        private val CATEGORY_REGEX = Regex("""#\s*([^\s#]+)""")
    }
}
