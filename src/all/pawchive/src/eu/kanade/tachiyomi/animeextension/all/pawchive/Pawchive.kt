package eu.kanade.tachiyomi.animeextension.all.pawchive

import android.text.Html
import android.webkit.WebSettings
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.applicationContext
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import kotlin.coroutines.cancellation.CancellationException

/**
 * Pawchive 公开归档源。
 *
 * - 列表优先使用站点 API；热门页读取 HTML 榜单。
 * - 帖子 = 番剧，正文图片 / GIF / 视频 = 剧集。
 * - 搜索支持“帖子搜索”和“作者搜索”；作者搜索先下载站点全量作者索引再在本地匹配。
 * - 站点本身是公开的 Patreon / Pixiv Fanbox / SubscribeStar 帖子归档；
 *   无预览权限的文件只显示公开缩略图，不越过登录、付费或权限限制。
 */
@Source
class Pawchive(
    override val lang: String,
    override val id: Long,
) : AniSource() {

    override val name = "Pawchive"
    override val baseUrl = "https://pawchive.pw"
    override val supportsLatest = true

    private val webViewUserAgent: String by lazy {
        runCatching { WebSettings.getDefaultUserAgent(applicationContext) }
            .getOrDefault(FALLBACK_USER_AGENT)
    }

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val creatorsMutex = Mutex()
    private var creatorsCache: List<PawCreator>? = null
    private var creatorsCachedAt = 0L

    // ============================== 列表 ==============================

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", webViewUserAgent)
        .set("Referer", "$baseUrl/")
        .set("Accept", "application/json, text/html;q=0.9, */*;q=0.8")
        .set("Accept-Language", "en-US,en;q=0.9")

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        SearchModeFilter(),
        AnimeFilter.Header("“作者搜索”模式：搜索框填作者名（如 虚子）或 patreon:63398464；首次会下载全部作者列表，稍慢。"),
    )

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        if (page < 1) return AnimesPage(emptyList(), false)
        val document = getDocument("$baseUrl/posts/popular?o=${(page - 1) * PAGE_SIZE}")
        val items = document.select("article.post-card").mapNotNull(::parseCard)
        val total = Regex("""of\s+(\d+)""")
            .find(document.selectFirst(".paginator small")?.text().orEmpty())
            ?.groupValues
            ?.get(1)
            ?.toIntOrNull()
        val hasNext = if (total != null) page * PAGE_SIZE < total else items.size == PAGE_SIZE
        return AnimesPage(items, hasNext)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        if (page < 1) return AnimesPage(emptyList(), false)
        val url = "$baseUrl/api/v1/posts".toHttpUrl().newBuilder()
            .addQueryParameter("o", ((page - 1) * PAGE_SIZE).toString())
            .build()
        return postsPage(url)
    }

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        if (page < 1) return AnimesPage(emptyList(), false)
        val keyword = query.trim()
        if (keyword.isEmpty()) return getLatestUpdates(page)

        if (filters.firstInstanceOrNull<SearchModeFilter>()?.state == SEARCH_MODE_AUTHOR) {
            return authorPostsPage(page, keyword)
        }

        val url = "$baseUrl/api/v1/posts".toHttpUrl().newBuilder()
            .addQueryParameter("q", keyword)
            .addQueryParameter("o", ((page - 1) * PAGE_SIZE).toString())
            .build()
        return postsPage(url)
    }

    private suspend fun authorPostsPage(page: Int, authorQuery: String): AnimesPage {
        val creator = resolveCreator(authorQuery)
        val url = "$baseUrl/api/v1/${creator.service}/user/${creator.id}".toHttpUrl().newBuilder()
            .addQueryParameter("o", ((page - 1) * PAGE_SIZE).toString())
            .build()
        val posts = getJson(url).parseAs<List<PawPost>>(json)
        return AnimesPage(posts.map { toAnime(it, creator.name) }, posts.size == PAGE_SIZE)
    }

    private suspend fun postsPage(url: HttpUrl): AnimesPage {
        val posts = getJson(url).parseAs<List<PawPost>>(json)
        return AnimesPage(posts.map(::toAnime), posts.size == PAGE_SIZE)
    }

    private suspend fun resolveCreator(query: String): PawCreator {
        parseCreatorReference(query)?.let { return it }

        val creators = allCreators()
        val needle = query.trim().trimStart('@')
        val exact = creators.filter { creator ->
            creator.name.equals(needle, ignoreCase = true) ||
                creator.publicId?.equals(needle, ignoreCase = true) == true ||
                creator.id == needle
        }
        val matches = exact.ifEmpty {
            creators.filter { creator ->
                creator.name.contains(needle, ignoreCase = true) ||
                    creator.publicId?.contains(needle, ignoreCase = true) == true
            }
        }
        return matches.maxByOrNull { it.favorited }
            ?: throw Exception(
                "Pawchive：未找到作者“$needle”。请输入作者名，或 service:ID（如 patreon:63398464）。",
            )
    }

    private suspend fun allCreators(): List<PawCreator> = creatorsMutex.withLock {
        val cached = creatorsCache
        if (cached != null && System.currentTimeMillis() - creatorsCachedAt < CREATOR_CACHE_MS) {
            return@withLock cached
        }
        getJson("$baseUrl/api/v1/creators")
            .parseAs<List<PawCreator>>(json)
            .also {
                creatorsCache = it
                creatorsCachedAt = System.currentTimeMillis()
            }
    }

    private fun parseCreatorReference(input: String): PawCreator? {
        val value = input.trim()
        CREATOR_URL_REGEX.find(value)?.let { match ->
            val service = match.groupValues[1].lowercase()
            val id = match.groupValues[2]
            if (service in KNOWN_SERVICES && id.isNotBlank()) {
                return PawCreator(id = id, service = service)
            }
        }
        val direct = CREATOR_REFERENCE_REGEX.matchEntire(value) ?: return null
        val service = direct.groupValues[1].lowercase()
        val id = direct.groupValues[2]
        if (service !in KNOWN_SERVICES || id.isBlank()) return null
        return PawCreator(id = id, service = service)
    }

    private fun toAnime(post: PawPost, authorName: String? = null): SAnime {
        val service = serviceLabel(post.service)
        return SAnime.create().apply {
            url = postPath(post)
            title = cleanTitle(post.title).ifBlank { "Pawchive #${post.id}" }
            author = authorName?.trim()?.takeIf { it.isNotEmpty() } ?: service.ifBlank { null }
            genre = service.ifBlank { null }
            thumbnail_url = thumbnailUrl(post.file)
                ?: post.attachments.firstNotNullOfOrNull { thumbnailUrl(it) }
            description = buildString {
                append("Pawchive · ").append(service.ifBlank { post.service })
                post.published?.let { append(" · ").append(dateOf(it)) }
                val snippet = plainText(post.substring.orEmpty())
                if (snippet.isNotBlank()) append('\n').append(snippet.take(SNIPPET_LIMIT))
            }
            status = SAnime.COMPLETED
            update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
            initialized = false
        }
    }

    private fun parseCard(card: Element): SAnime? {
        val link = card.selectFirst("a[href*='/post/']") ?: return null
        val href = link.attr("href").takeIf { it.isNotBlank() } ?: return null
        val id = card.attr("data-id").ifBlank {
            POST_ID_REGEX.find(href)?.groupValues?.get(1).orEmpty()
        }
        val service = card.attr("data-service").ifBlank {
            POST_PATH_REGEX.find(href)?.groupValues?.get(1).orEmpty()
        }
        val title = card.selectFirst(".post-card__header")?.text()?.trim()?.ifBlank { null }
            ?: link.selectFirst("img")?.attr("alt")?.trim()?.ifBlank { null }
            ?: "Pawchive #$id"
        val thumbnail = card.selectFirst("img.post-card__image")
            ?.let { absoluteUrl(it.attr("src").ifBlank { it.attr("data-src") }) }
        val date = dateOf(card.selectFirst("time.timestamp")?.attr("datetime"))

        return SAnime.create().apply {
            url = absolutePath(href)
            this.title = cleanTitle(title)
            author = serviceLabel(service).ifBlank { null }
            genre = serviceLabel(service).ifBlank { null }
            thumbnail_url = thumbnail
            description = buildString {
                append("Pawchive · ").append(serviceLabel(service).ifBlank { service })
                if (date != null) append(" · ").append(date)
            }
            status = SAnime.COMPLETED
            update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
            initialized = false
        }
    }

    // ============================== 详情 / 剧集 ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val ref = parsePostRef(anime.url)
            ?: throw Exception("Pawchive：无法识别帖子地址，请刷新列表后重试。")
        val post = getJson("$baseUrl/api/v1/${ref.service}/user/${ref.user}/post/${ref.id}")
            .parseAs<PawPost>(json)
        val creator = fetchCreator(ref)
        val service = serviceLabel(post.service.ifBlank { ref.service })
        val media = mediaItems(post)
        val bodyImages = contentImages(post.content)

        val newAnime = if (fetchDetails) {
            val title = cleanTitle(post.title).ifBlank { "Pawchive #${post.id}" }
            val body = plainText(post.content.orEmpty())
            val tags = parseTags(post.tags)
            val attachmentNames = post.attachments.mapNotNull { it.name?.trim()?.takeIf(String::isNotEmpty) }
            SAnime.create().apply {
                url = postPath(post)
                this.title = title
                author = creator ?: service.ifBlank { null }
                genre = tags.take(3).joinToString(", ").ifBlank { service }.ifBlank { null }
                thumbnail_url = thumbnailUrl(post.file)
                    ?: post.attachments.firstNotNullOfOrNull { thumbnailUrl(it) }
                    ?: bodyImages.firstOrNull()
                description = buildString {
                    if (!creator.isNullOrBlank()) append("作者：").append(creator).append('\n')
                    append("来源：").append(service.ifBlank { post.service })
                    post.published?.let { append('\n').append("发布：").append(it.replace('T', ' ')) }
                    if (tags.isNotEmpty()) {
                        append('\n').append("标签：").append(tags.take(12).joinToString(", "))
                    }
                    if (body.isNotBlank()) {
                        append("\n\n").append(body.take(DESCRIPTION_LIMIT))
                    } else {
                        append("\n\n（正文为空，可能只有图片、视频或附件。）")
                    }
                    if (post.file?.previewOnly == true) {
                        append("\n\n该帖主文件标记为仅预览，站点没有公开完整文件。")
                    }
                    if (attachmentNames.isNotEmpty()) {
                        append("\n\n附件：").append(attachmentNames.joinToString("、"))
                    }
                    append("\n\n原帖：").append(baseUrl).append(postPath(post))
                    append("\n（图片 / GIF / 视频已列在剧集；完整文件、压缩包或网盘内容请点右上角在 WebView 打开原帖。）")
                }
                status = SAnime.COMPLETED
                update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
            }
        } else {
            anime
        }

        val newEpisodes = if (fetchEpisodes) {
            media.mapIndexed { index, item ->
                SEpisode.create().apply {
                    url = item.url
                    name = item.name.ifBlank { mediaName(item.url, index + 1) }
                    episode_number = (index + 1).toFloat()
                    scanlator = NAME
                }
            }
        } else {
            episodes
        }

        return SAnimeUpdate(newAnime, newEpisodes)
    }

    private suspend fun fetchCreator(ref: PostRef): String? = try {
        getJson("$baseUrl/api/v1/${ref.service}/user/${ref.user}/profile")
            .parseAs<PawProfile>(json)
            .name
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private fun mediaItems(post: PawPost): List<MediaItem> {
        val result = LinkedHashMap<String, String>()

        fun add(url: String?, name: String) {
            if (url.isNullOrBlank()) return
            result.putIfAbsent(url, name)
        }

        post.file?.let { file ->
            if (isImage(file)) add(mediaUrl(file), "预览图")
            if (isVideo(file)) add(mediaUrl(file), "视频")
        }
        post.attachments.forEachIndexed { index, file ->
            when {
                isImage(file) -> add(mediaUrl(file), file.name?.takeIf { it.isNotBlank() } ?: "图片 ${index + 1}")
                isVideo(file) -> add(mediaUrl(file), file.name?.takeIf { it.isNotBlank() } ?: "视频 ${index + 1}")
            }
        }
        contentImages(post.content).forEachIndexed { index, url ->
            add(url, "内容图 ${index + 1}")
        }

        return result.map { (url, name) -> MediaItem(url, name) }
    }

    private fun contentImages(content: String?): List<String> {
        if (content.isNullOrBlank()) return emptyList()
        val document = Jsoup.parse(content, baseUrl)
        return document.select("img").mapNotNull { image ->
            val raw = image.attr("src").ifBlank { image.attr("data-src") }
            absoluteUrl(raw)
        }.distinct()
    }

    // ============================== 播放 ==============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        if (episode.url.isBlank()) return emptyList()
        return listOf(Hoster(hosterUrl = episode.url, hosterName = NAME))
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        if (url.isBlank()) return emptyList()
        return listOf(
            Video(
                videoUrl = url,
                videoTitle = mediaName(url, 1),
                headers = mediaHeaders(url),
            ),
        )
    }

    // ============================== 网络 ==============================

    private suspend fun getJson(url: String): String = getJson(url.toHttpUrl())

    private suspend fun getJson(url: HttpUrl): String {
        val response = client.get(
            url,
            headers,
            cacheControl = CacheControl.FORCE_NETWORK,
            ensureSuccess = false,
        )
        return response.use { res ->
            val body = res.body.string()
            if (!res.isSuccessful) {
                if (res.code == 403) throw Exception(CLOUDFLARE_MESSAGE)
                if (res.code == 404) throw Exception("Pawchive：内容不存在或已被删除（HTTP 404）。")
                throw Exception("Pawchive：HTTP ${res.code}")
            }
            checkHtmlChallenge(body)
            body
        }
    }

    private suspend fun getDocument(url: String): Document {
        val response = client.get(
            url,
            headers,
            cacheControl = CacheControl.FORCE_NETWORK,
            ensureSuccess = false,
        )
        val document = response.use { res ->
            if (!res.isSuccessful) {
                if (res.code == 403) throw Exception(CLOUDFLARE_MESSAGE)
                throw Exception("Pawchive：HTTP ${res.code}")
            }
            res.asJsoup()
        }
        checkChallenge(document)
        return document
    }

    private fun checkHtmlChallenge(body: String) {
        val head = body.take(2000)
        if (head.contains("Just a moment", ignoreCase = true) ||
            head.contains("Attention Required", ignoreCase = true) ||
            head.contains("cf-chl", ignoreCase = true)
        ) {
            throw Exception(CLOUDFLARE_MESSAGE)
        }
    }

    private fun checkChallenge(document: Document) {
        val title = document.title()
        if (title.contains("Just a moment", ignoreCase = true) ||
            title.contains("Attention Required", ignoreCase = true) ||
            document.selectFirst("form#challenge-form") != null
        ) {
            throw Exception(CLOUDFLARE_MESSAGE)
        }
    }

    // ============================== 解析工具 ==============================

    private fun parsePostRef(url: String): PostRef? {
        val match = POST_PATH_REGEX.find(url) ?: return null
        return PostRef(
            service = match.groupValues[1],
            user = match.groupValues[2],
            id = match.groupValues[3],
        )
    }

    private fun postPath(post: PawPost): String =
        "/${post.service}/user/${post.user}/post/${post.id}"

    private fun absolutePath(raw: String): String {
        val value = raw.trim()
        return when {
            value.startsWith(baseUrl) -> value.removePrefix(baseUrl)
            value.startsWith("/") -> value
            else -> "/$value"
        }
    }

    private fun absoluteUrl(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty() || value.startsWith("data:", ignoreCase = true) ||
            value.startsWith("javascript:", ignoreCase = true)
        ) {
            return null
        }
        return when {
            value.startsWith("//") -> "https:$value"
            value.startsWith("https://", ignoreCase = true) ||
                value.startsWith("http://", ignoreCase = true) -> value
            value.startsWith("/") -> baseUrl + value
            else -> "$baseUrl/$value"
        }
    }

    private fun thumbnailUrl(file: PawFile?): String? {
        if (file == null) return null
        val path = file.path?.takeIf { it.isNotBlank() } ?: return null
        return "https://img.pawchive.pw/thumbnail/data$path"
    }

    private fun fullUrl(file: PawFile?): String? {
        if (file == null) return null
        val path = file.path?.takeIf { it.isNotBlank() } ?: return null
        val server = file.server?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: return null
        return "$server/data$path"
    }

    private fun mediaUrl(file: PawFile): String? {
        if (file.previewOnly) return thumbnailUrl(file)
        return fullUrl(file) ?: thumbnailUrl(file)
    }

    private fun isImage(file: PawFile): Boolean = hasExtension(file, IMAGE_EXTENSIONS)

    private fun isVideo(file: PawFile): Boolean = hasExtension(file, VIDEO_EXTENSIONS)

    private fun hasExtension(file: PawFile, extensions: Set<String>): Boolean {
        val value = file.name?.takeIf { it.isNotBlank() } ?: file.path ?: return false
        val ext = value.substringBefore('?').substringAfterLast('.', "").lowercase()
        return ext in extensions
    }

    private fun mediaName(url: String, index: Int): String {
        val ext = url.substringBefore('?').substringAfterLast('.', "").lowercase()
        return when {
            ext == "gif" -> "动图 $index"
            ext in VIDEO_EXTENSIONS -> "视频 $index"
            else -> "图片 $index"
        }
    }

    private fun mediaHeaders(url: String): Headers {
        if (!url.contains("pawchive.pw", ignoreCase = true)) return headers
        return headers
    }

    private fun serviceLabel(service: String): String = when (service.lowercase()) {
        "fanbox" -> "Pixiv Fanbox"
        "patreon" -> "Patreon"
        "subscribestar" -> "SubscribeStar"
        else -> service.replaceFirstChar { it.uppercase() }
    }

    private fun dateOf(value: String?): String? =
        value?.trim()?.takeIf { it.length >= 10 }?.substring(0, 10)

    private fun cleanTitle(value: String): String =
        runCatching { Jsoup.parse(value).text() }.getOrDefault(value).trim()

    private fun plainText(html: String): String {
        val text = runCatching {
            Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY).toString()
        }.getOrDefault(html)
        return text
            .replace('\u00A0', ' ')
            .lines()
            .joinToString("\n") { it.trim() }
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()
    }

    private fun parseTags(raw: String?): List<String> {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        return value
            .removePrefix("{")
            .removeSuffix("}")
            .split(',')
            .map { it.trim().removeSurrounding("\"") }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    private data class PostRef(
        val service: String,
        val user: String,
        val id: String,
    )

    private data class MediaItem(
        val url: String,
        val name: String,
    )

    companion object {
        private const val NAME = "Pawchive"
        private const val FALLBACK_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val PAGE_SIZE = 50
        private const val SEARCH_MODE_AUTHOR = 1
        private const val CREATOR_CACHE_MS = 60 * 60 * 1000L
        private const val DESCRIPTION_LIMIT = 3000
        private const val SNIPPET_LIMIT = 500
        private const val CLOUDFLARE_MESSAGE =
            "Pawchive：被 Cloudflare 拦住，请先在 Aniyomi 的 WebView 打开 Pawchive 完成验证，再回来刷新。"

        private val POST_PATH_REGEX = Regex("""/([^/]+)/user/([^/]+)/post/(\d+)""")
        private val POST_ID_REGEX = Regex("""/post/(\d+)""")
        private val CREATOR_URL_REGEX = Regex("""/([A-Za-z0-9_-]+)/user/([A-Za-z0-9_-]+)(?:/|$)""")
        private val CREATOR_REFERENCE_REGEX = Regex("""^([A-Za-z0-9_-]+)[:/]([A-Za-z0-9_-]+)$""")
        private val KNOWN_SERVICES = setOf("patreon", "fanbox", "subscribestar")
        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "avif")
        private val VIDEO_EXTENSIONS = setOf("mp4", "webm", "mov", "m4v", "m3u8")
    }
}

private class SearchModeFilter : AnimeFilter.Select<String>(
    "搜索方式",
    arrayOf("帖子搜索", "作者搜索"),
)
