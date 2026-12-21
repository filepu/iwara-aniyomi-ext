package eu.kanade.tachiyomi.animeextension.all.kknow

import android.text.Html
import android.webkit.CookieManager
import android.webkit.WebSettings
import aniyomi.lib.imgserver.ImageServerManager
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
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.applicationContext
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * KKnow (Koikatu!) 论坛只读源。
 *
 * - 「热门 / 最近更新」从 Sharing + Archive 读取主题并排除置顶，分别按回复数 / 最近回复排序。
 * - 搜索使用 XenForo 的标题搜索，避免一个请求/求物长帖刷满整页；版块筛选在本地过滤。
 * - 列表封面由本机图片代理按需读取主题首帖图片；帖子里只展示公开可见的首帖图片和视频。
 * - 登录、Cloudflare 验证和附件权限由 Aniyomi 的 WebView 处理；扩展不保存账号密码。
 */
@Source
class KKnow(
    override val lang: String,
    override val id: Long,
) : AniSource() {

    override val name = "KKnow"
    override val baseUrl = "https://kknow.cc"
    override val supportsLatest = true

    private val webViewUserAgent: String by lazy {
        runCatching { WebSettings.getDefaultUserAgent(applicationContext) }
            .getOrDefault(FALLBACK_USER_AGENT)
    }

    private val imageClient: OkHttpClient by lazy {
        client.newBuilder()
            .callTimeout(IMAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    private val imageServer by lazy {
        ImageServerManager(
            client = imageClient,
            userAgent = webViewUserAgent,
            referer = "$baseUrl/",
            preferredPort = COVER_PORT,
            maxCacheEntries = 8,
            accept = HTML_ACCEPT,
            transform = ::coverBytes,
            validateRemote = { it.startsWith("$baseUrl/threads/") },
        )
    }

    init {
        runCatching { imageServer.ensureStarted() }
    }

    private val searchClient: OkHttpClient by lazy {
        client.newBuilder()
            .followRedirects(false)
            .build()
    }

    private val searchPostHeaders: Headers by lazy {
        headers.newBuilder()
            .set("Referer", "$baseUrl/search/")
            .set("Origin", baseUrl)
            .build()
    }

    private val feedMutex = Mutex()
    private val feedSessions = ConcurrentHashMap<String, FeedSession>()
    private val searchSessions = ConcurrentHashMap<String, SearchSession>()

    // ============================== 列表 ==============================

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", webViewUserAgent)
        .set("Referer", "$baseUrl/")
        .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .set("Accept-Language", "en-US,en;q=0.9")

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("热门/最近更新 = Sharing + Archive，排除置顶；搜索使用站内标题搜索，版块筛选在本地过滤。站点搜索或部分附件需要先在 WebView 打开 kknow.cc 完成验证/登录。"),
        BoardFilter(),
        SortFilter(),
    )

    override suspend fun getPopularAnime(page: Int): AnimesPage = feedPage("popular", page)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = feedPage("latest", page)

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val board = boardOf(filters)
        val sort = sortOf(filters)
        val keyword = query.trim()

        if (keyword.isEmpty()) {
            if (board == 0) {
                return if (sort == "replies") getPopularAnime(page) else getLatestUpdates(page)
            }
            return boardPage(page, board, sort)
        }

        return searchPage(page, keyword, board, sort)
    }

    private suspend fun feedPage(mode: String, page: Int): AnimesPage = feedMutex.withLock {
        if (page < 1) return@withLock AnimesPage(emptyList(), false)
        val now = System.currentTimeMillis()
        val current = feedSessions[mode]
        val session = if (current == null || (page <= 1 && now - current.loadedAt > FEED_CACHE_TTL_MS)) {
            FeedSession(loadFeed(mode), now).also { feedSessions[mode] = it }
        } else {
            current
        }

        val start = (page - 1) * PAGE_SIZE
        val end = page * PAGE_SIZE
        if (start >= session.entries.size) return@withLock AnimesPage(emptyList(), false)
        AnimesPage(
            session.entries.subList(start, minOf(end, session.entries.size)).map { it.anime },
            session.entries.size > end,
        )
    }

    private suspend fun loadFeed(mode: String): List<FeedEntry> {
        val order = if (mode == "popular") "reply_count" else null
        val entries = coroutineScope {
            val sharing = async { collectFeedBoard(SHARING_PATH, order, SHARING_FEED_PAGES) }
            val archive = async { collectFeedBoard(ARCHIVE_PATH, order, ARCHIVE_FEED_PAGES) }
            sharing.await() + archive.await()
        }
        val sorted = if (mode == "popular") {
            entries.sortedWith(
                compareByDescending<FeedEntry> { it.replies }
                    .thenByDescending { it.timestamp },
            )
        } else {
            entries.sortedWith(
                compareByDescending<FeedEntry> { it.timestamp }
                    .thenByDescending { it.replies },
            )
        }
        return sorted.distinctBy { it.anime.url }
    }

    private suspend fun collectFeedBoard(
        boardPath: String,
        order: String?,
        maxPages: Int,
    ): List<FeedEntry> {
        val result = ArrayList<FeedEntry>()
        for (page in 1..maxPages) {
            val document = getDocument(forumUrl(boardPath, order, page))
            val entries = parseForumEntries(document, boardPath)
            if (entries.isEmpty()) break
            result += entries
        }
        return result
    }

    private suspend fun boardPage(page: Int, board: Int, sort: String): AnimesPage {
        val path = boardPath(board) ?: return AnimesPage(emptyList(), false)
        val order = if (sort == "replies") "reply_count" else null
        val document = getDocument(forumUrl(path, order, page))
        return AnimesPage(
            parseForumEntries(document, path).map { it.anime },
            page < parseBoardMaxPage(document),
        )
    }

    private fun parseForumEntries(document: Document, boardPath: String): List<FeedEntry> {
        val board = boardName(boardPath)
        val result = ArrayList<FeedEntry>()
        val seen = HashSet<String>()

        if (document.selectFirst("article.message--article") != null) {
            for (article in document.select("article.message--article")) {
                val link = article.select("h2.article-title a[href*='/threads/']")
                    .firstOrNull { it.text().isNotBlank() }
                    ?: continue
                val slug = threadSlug(link.attr("href")) ?: continue
                if (!seen.add(slug)) continue
                val timestamp = article.selectFirst("time.u-dt")
                    ?.attr("data-time")
                    ?.toLongOrNull()
                    ?: 0L
                val replies = parseCompactCount(
                    article.selectFirst("a.actionBar-action--replies")?.text(),
                )
                result.add(
                    FeedEntry(
                        anime = threadAnime(
                            slug = slug,
                            title = cleanThreadTitle(link),
                            author = article.attr("data-author").takeIf { it.isNotBlank() },
                            board = board,
                        ),
                        replies = replies,
                        timestamp = timestamp,
                    ),
                )
            }
            return result
        }

        for (row in document.select(".structItem--thread")) {
            if (row.selectFirst(".structItem-status--sticky") != null) continue
            val link = row.selectFirst(".structItem-title a[data-tp-primary]")
                ?: row.select(".structItem-title a[href*='/threads/']")
                    .firstOrNull { it.text().isNotBlank() }
                ?: continue
            val slug = threadSlug(link.attr("href")) ?: continue
            if (!seen.add(slug)) continue

            val timestamp = row.selectFirst(".structItem-latestDate")
                ?.attr("data-time")
                ?.toLongOrNull()
                ?: row.selectFirst("time.u-dt")?.attr("data-time")?.toLongOrNull()
                ?: 0L
            val replies = row.select("dl.pairs")
                .firstOrNull { it.selectFirst("dt")?.text()?.trim().equals("Replies", ignoreCase = true) }
                ?.selectFirst("dd")
                ?.text()
                ?.let(::parseCompactCount)
                ?: 0
            val author = row.attr("data-author").ifBlank {
                row.selectFirst(".structItem-parts .username")?.text().orEmpty()
            }

            result.add(
                FeedEntry(
                    anime = threadAnime(
                        slug = slug,
                        title = cleanThreadTitle(link),
                        author = author.ifBlank { null },
                        board = board,
                    ),
                    replies = replies,
                    timestamp = timestamp,
                ),
            )
        }
        return result
    }

    private fun threadAnime(
        slug: String,
        title: String,
        author: String?,
        board: String,
    ): SAnime = SAnime.create().apply {
        url = "/threads/$slug/"
        this.title = title.ifBlank { "KKnow #$slug" }
        this.author = author
        genre = board
        description = "KKnow · $board"
        thumbnail_url = coverUrl(slug)
        status = SAnime.COMPLETED
        update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
        initialized = false
    }

    private suspend fun searchPage(
        page: Int,
        keyword: String,
        board: Int,
        sort: String,
    ): AnimesPage {
        if (page < 1) return AnimesPage(emptyList(), false)
        val key = "$keyword\u0000$board\u0000$sort"
        val session = if (page <= 1) {
            startSearch(key, keyword, board, sort)
        } else {
            searchSessions[key]
                ?: throw Exception("KKnow：搜索会话已过期，请返回第一页重新搜索。")
        }

        val end = page * PAGE_SIZE
        while (session.items.size <= end && !session.exhausted) {
            if (session.nextSitePage > session.maxPage) {
                session.exhausted = true
                break
            }
            val document = getDocument(pageUrl(session.location, session.nextSitePage))
            session.items += parseSearchRows(document, board)
            session.maxPage = maxOf(session.maxPage, parseSearchMaxPage(document))
            session.nextSitePage++
            if (session.nextSitePage > session.maxPage) session.exhausted = true
        }

        val start = (page - 1) * PAGE_SIZE
        if (start >= session.items.size) return AnimesPage(emptyList(), false)
        return AnimesPage(
            session.items.subList(start, minOf(end, session.items.size)),
            session.items.size > end,
        )
    }

    private suspend fun startSearch(
        key: String,
        keyword: String,
        board: Int,
        sort: String,
    ): SearchSession {
        val token = getDocument("$baseUrl/search/")
            .selectFirst("input[name=_xfToken]")
            ?.attr("value")
            ?.takeIf { it.isNotBlank() }
            ?: throw Exception("KKnow：站点搜索页面缺少令牌，请稍后重试。")

        val form = FormBody.Builder()
            .add("_xfToken", token)
            .add("keywords", keyword)
            .add("c[title_only]", "1")
            .add("c[users]", "")
            .add("c[newer_than]", "")
            .add("c[older_than]", "")
            .add("order", sort)
            .add("search_type", "")
            .build()

        val response = searchClient.post(
            "$baseUrl/search/search",
            searchPostHeaders,
            form,
            ensureSuccess = false,
        )
        val code = response.code
        val location = response.header("Location")
        val errorBody = if (location.isNullOrBlank()) response.body.string() else ""
        response.close()

        if (location.isNullOrBlank()) {
            if (code == 400 && errorBody.contains("Security error", ignoreCase = true)) {
                throw Exception(SEARCH_SECURITY_MESSAGE)
            }
            if (code == 403) throw Exception(CLOUDFLARE_MESSAGE)
            throw Exception("KKnow：搜索提交失败（HTTP $code）。")
        }

        val absoluteLocation = if (location.startsWith("http", ignoreCase = true)) {
            location
        } else {
            "$baseUrl$location"
        }
        val document = getDocument(absoluteLocation)
        val session = SearchSession(
            location = absoluteLocation,
            maxPage = parseSearchMaxPage(document),
            nextSitePage = 2,
        )
        session.items += parseSearchRows(document, board)
        if (session.maxPage <= 1) session.exhausted = true
        if (searchSessions.size >= MAX_SEARCH_SESSIONS && !searchSessions.containsKey(key)) {
            searchSessions.keys.firstOrNull()?.let(searchSessions::remove)
        }
        searchSessions[key] = session
        return session
    }

    private fun parseSearchRows(document: Document, board: Int): List<SAnime> {
        val result = ArrayList<SAnime>()
        val seen = HashSet<String>()
        for (row in document.select("li.block-row")) {
            val link = row.selectFirst("h3.contentRow-title a[href*='/threads/']") ?: continue
            val slug = threadSlug(link.attr("href")) ?: continue
            if (board != 0 && forumIdOf(row.selectFirst("a[href*='/forums/']")?.attr("href").orEmpty()) != board) {
                continue
            }
            if (!seen.add(slug)) continue

            val forum = row.selectFirst("a[href*='/forums/']")?.text()?.trim().orEmpty()
            val author = row.attr("data-author").ifBlank {
                row.selectFirst(".username")?.text().orEmpty()
            }
            val snippet = row.selectFirst(".contentRow-snippet")?.text()?.trim().orEmpty()
            result.add(
                SAnime.create().apply {
                    url = "/threads/$slug/"
                    title = cleanThreadTitle(link).ifBlank { "KKnow #$slug" }
                    this.author = author.ifBlank { null }
                    genre = forum.ifBlank { "KKnow" }
                    description = buildString {
                        append("KKnow")
                        if (forum.isNotBlank()) append(" · ").append(forum)
                        if (snippet.isNotBlank()) append("\n").append(snippet)
                    }
                    thumbnail_url = coverUrl(slug)
                    status = SAnime.COMPLETED
                    update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
                    initialized = false
                },
            )
        }
        return result
    }

    private fun parseSearchMaxPage(document: Document): Int {
        var max = 1
        for (link in document.select("a[href*='page=']")) {
            val page = SEARCH_PAGE_REGEX.find(link.attr("href"))
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull()
                ?: continue
            if (page > max) max = page
        }
        return max
    }

    // ============================== 详情 / 剧集 ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val slug = threadSlug(anime.url)
            ?: throw Exception("KKnow：无法识别主题地址，请刷新列表后重试。")
        val document = getDocument("$baseUrl/threads/$slug/")
        val firstPost = document.select("article.message")
            .firstOrNull { it.hasClass("message--post") || it.hasClass("message--article") }
            ?: throw Exception("KKnow：帖子正文解析失败（可能无权访问或帖子已删除）。")
        val content = firstPost.selectFirst("article.message-body .bbWrapper")
            ?: firstPost.selectFirst(".bbWrapper")
            ?: throw Exception("KKnow：帖子正文为空或解析失败。")
        val media = mediaItems(content)
        val images = media.filter { !isVideoUrl(it.url) }.map { it.url }

        val newAnime = if (fetchDetails) {
            val postTitle = cleanThreadTitle(document.selectFirst("h1.p-title-value"))
                .ifBlank { anime.title }
            val postAuthor = firstPost.attr("data-author").ifBlank {
                firstPost.selectFirst(".message-name .username")?.text().orEmpty()
            }
            val board = anime.genre.orEmpty()
            val published = firstPost.selectFirst("time.u-dt")?.attr("data-time")?.toLongOrNull()
            val body = plainText(content.html())
            SAnime.create().apply {
                url = "/threads/$slug/"
                this.title = postTitle.ifBlank { "KKnow #$slug" }
                this.author = postAuthor.ifBlank { anime.author }
                genre = board.ifBlank { "KKnow" }
                thumbnail_url = images.firstOrNull() ?: anime.thumbnail_url
                description = buildString {
                    append("KKnow")
                    if (board.isNotBlank()) append(" · ").append(board)
                    if (postAuthor.isNotBlank()) {
                        append('\n').append("作者：").append(postAuthor)
                    }
                    if (published != null && published > 0) {
                        append('\n').append("发布：").append(timestampDate(published))
                    }
                    if (body.isNotBlank()) {
                        append("\n\n").append(body.take(DESCRIPTION_LIMIT))
                    } else {
                        append("\n\n（正文为空，可能只有图片、视频或附件。）")
                    }
                    append("\n\n原帖：").append(baseUrl).append("/threads/$slug/")
                    append("\n（首帖图片 / 视频已列在剧集；附件、网盘链接和需要登录或购买的隐藏内容请在 WebView 打开原帖查看。）")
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

    private fun mediaItems(content: Element): List<MediaItem> {
        val result = LinkedHashMap<String, String>()

        for (image in content.select("img")) {
            if (image.hasClass("smilie") || image.hasClass("js-reaction") ||
                image.hasClass("reaction-sprite")
            ) {
                continue
            }
            val raw = image.attr("data-url")
                .ifBlank { image.attr("data-src") }
                .ifBlank { image.attr("src") }
            val url = absoluteUrl(raw) ?: continue
            if (url.contains("/data/avatars/", ignoreCase = true) ||
                url.contains("reaction", ignoreCase = true)
            ) {
                continue
            }
            result.putIfAbsent(url, mediaName(url, result.size + 1))
        }

        for (source in content.select("video[src], video source[src]")) {
            val url = absoluteUrl(source.attr("src")) ?: continue
            result.putIfAbsent(url, mediaName(url, result.size + 1))
        }
        for (link in content.select("a[href]")) {
            val url = absoluteUrl(link.attr("href")) ?: continue
            if (VIDEO_REGEX.containsMatchIn(url)) result.putIfAbsent(url, mediaName(url, result.size + 1))
        }

        return result.map { (url, name) -> MediaItem(url, name) }.take(MAX_PREVIEWS)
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

    private suspend fun getDocument(url: String): Document {
        val response = client.get(
            url,
            headers,
            cacheControl = CacheControl.FORCE_NETWORK,
            ensureSuccess = false,
        )
        return response.use { res ->
            if (!res.isSuccessful) {
                if (res.code == 403) throw Exception(CLOUDFLARE_MESSAGE)
                if (res.code == 404) throw Exception("KKnow：内容不存在或已被删除（HTTP 404）。")
                throw Exception("KKnow：HTTP ${res.code}")
            }
            val document = res.asJsoup()
            checkDocument(document)
            document
        }
    }

    private fun checkDocument(document: Document) {
        val title = document.title()
        if (title.contains("Just a moment", ignoreCase = true) ||
            title.contains("Attention Required", ignoreCase = true) ||
            document.selectFirst("form#challenge-form") != null
        ) {
            throw Exception(CLOUDFLARE_MESSAGE)
        }
        val block = document.selectFirst(".blockMessage")?.text().orEmpty()
        if (document.text().contains("Security error occurred", ignoreCase = true)) {
            throw Exception(SEARCH_SECURITY_MESSAGE)
        }
        if (block.contains("must be logged in", ignoreCase = true) ||
            block.contains("Please log in", ignoreCase = true)
        ) {
            throw Exception(LOGIN_MESSAGE)
        }
        if (title.startsWith("Oops!", ignoreCase = true) &&
            !document.text().contains("Security error occurred", ignoreCase = true)
        ) {
            throw Exception("KKnow：页面加载失败，可能需要登录或内容已被删除。")
        }
    }

    // ============================== 解析工具 ==============================

    private fun forumUrl(boardPath: String, order: String?, page: Int): String {
        val path = if (page <= 1) {
            "$baseUrl/forums/$boardPath/"
        } else {
            "$baseUrl/forums/$boardPath/page-$page"
        }
        return if (order == null) path else "$path?order=$order&direction=desc"
    }

    private fun pageUrl(location: String, page: Int): String =
        location.toHttpUrl().newBuilder()
            .setQueryParameter("page", page.toString())
            .build()
            .toString()

    private fun parseBoardMaxPage(document: Document): Int {
        var max = 1
        for (link in document.select(".pageNav a[href*='/page-']")) {
            val page = PAGE_PATH_REGEX.find(link.attr("href"))
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull()
                ?: continue
            if (page > max) max = page
        }
        return max
    }

    private fun threadSlug(url: String): String? =
        THREAD_PATH_REGEX.find(url)?.groupValues?.get(1)

    private fun forumIdOf(url: String): Int? =
        FORUM_PATH_REGEX.find(url)?.groupValues?.get(1)?.toIntOrNull()

    private fun boardPath(board: Int): String? = when (board) {
        3 -> SHARING_PATH
        7 -> ARCHIVE_PATH
        5 -> OTHER_PATH
        else -> null
    }

    private fun boardName(path: String): String = when {
        path.startsWith("sharing.") -> "Sharing"
        path.startsWith("archive.") -> "Archive"
        path.startsWith("other.") -> "Other"
        else -> "KKnow"
    }

    private fun coverUrl(slug: String): String? =
        runCatching { imageServer.urlFor("$baseUrl/threads/$slug/") }.getOrNull()

    /** 图片代理拿到主题页 HTML 后，提取首帖第一张可访问图片。 */
    private fun coverBytes(htmlBytes: ByteArray): ByteArray? {
        val document = Jsoup.parse(String(htmlBytes, Charsets.UTF_8), baseUrl)
        val firstPost = document.select("article.message")
            .firstOrNull { it.hasClass("message--post") || it.hasClass("message--article") }
            ?: return null
        val content = firstPost.selectFirst("article.message-body .bbWrapper")
            ?: firstPost.selectFirst(".bbWrapper")
            ?: return null
        val urls = imageUrls(content).take(COVER_TRY_COUNT)
        for (url in urls) {
            fetchImageBytes(url)?.let { return it }
        }
        return null
    }

    private fun imageUrls(content: Element): List<String> {
        val urls = LinkedHashSet<String>()
        for (image in content.select("img")) {
            if (image.hasClass("smilie") || image.hasClass("js-reaction")) continue
            val raw = image.attr("data-url")
                .ifBlank { image.attr("data-src") }
                .ifBlank { image.attr("src") }
            val url = absoluteUrl(raw) ?: continue
            if (url.contains("/data/avatars/", ignoreCase = true) ||
                url.contains("reaction", ignoreCase = true)
            ) {
                continue
            }
            urls.add(url)
        }
        return urls.toList()
    }

    private fun fetchImageBytes(url: String): ByteArray? = runCatching {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", webViewUserAgent)
            .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
            .header("Referer", "$baseUrl/")
        if (url.contains("kknow.cc", ignoreCase = true)) {
            val cookie = runCatching { CookieManager.getInstance().getCookie(url) }
                .getOrNull()
                .orEmpty()
            if (cookie.isNotBlank()) builder.header("Cookie", cookie)
        }
        imageClient.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) return@use null
            response.body.bytes().takeIf(::looksLikeImage)
        }
    }.getOrNull()

    private fun looksLikeImage(bytes: ByteArray): Boolean = when {
        bytes.size > 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> true
        bytes.size > 8 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() -> true
        bytes.size > 6 && bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() -> true
        bytes.size > 12 && bytes.copyOfRange(0, 4).contentEquals("RIFF".toByteArray()) &&
            bytes.copyOfRange(8, 12).contentEquals("WEBP".toByteArray()) -> true
        bytes.size > 2 && bytes[0] == 'B'.code.toByte() && bytes[1] == 'M'.code.toByte() -> true
        bytes.size > 12 && bytes.copyOfRange(4, 8).contentEquals("ftyp".toByteArray()) -> true
        else -> false
    }

    private fun mediaHeaders(url: String): Headers {
        if (!url.contains("kknow.cc", ignoreCase = true)) return headers
        val cookie = runCatching { CookieManager.getInstance().getCookie(url) }
            .getOrNull()
            .orEmpty()
        if (cookie.isBlank()) return headers
        return headers.newBuilder().set("Cookie", cookie).build()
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

    private fun cleanThreadTitle(element: Element?): String {
        if (element == null) return ""
        val clone = element.clone()
        clone.select("span.label, span.label-append").remove()
        return cleanText(clone.text()).ifBlank { cleanText(element.text()) }
    }

    private fun cleanText(value: String): String =
        runCatching { Jsoup.parse(value).text() }.getOrDefault(value).trim()

    private fun parseCompactCount(value: String?): Int {
        val match = COUNT_REGEX.find(value.orEmpty()) ?: return 0
        val number = match.groupValues[1].toDoubleOrNull() ?: return 0
        val multiplier = when (match.groupValues[2].lowercase()) {
            "k" -> 1_000.0
            "m" -> 1_000_000.0
            else -> 1.0
        }
        return (number * multiplier).toInt()
    }

    private fun timestampDate(timestamp: Long): String {
        val format = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
        format.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
        return format.format(java.util.Date(timestamp * 1000))
    }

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

    private fun isVideoUrl(url: String): Boolean = VIDEO_REGEX.containsMatchIn(url)

    private fun mediaName(url: String, index: Int): String {
        val ext = url.substringBefore('?').substringAfterLast('.', "").lowercase()
        return when {
            ext == "gif" -> "动图 $index"
            ext in VIDEO_EXTENSIONS -> "视频 $index"
            else -> "图片 $index"
        }
    }

    private fun boardOf(filters: AnimeFilterList): Int {
        val state = filters.filterIsInstance<BoardFilter>().firstOrNull()?.state ?: 0
        return BOARD_IDS.getOrNull(state) ?: 0
    }

    private fun sortOf(filters: AnimeFilterList): String {
        val state = filters.filterIsInstance<SortFilter>().firstOrNull()?.state ?: 0
        return SORT_VALUES.getOrNull(state) ?: "date"
    }

    private data class FeedEntry(
        val anime: SAnime,
        val replies: Int,
        val timestamp: Long,
    )

    private data class FeedSession(
        val entries: List<FeedEntry>,
        val loadedAt: Long,
    )

    private class SearchSession(
        val location: String,
        var maxPage: Int,
        var nextSitePage: Int,
        val items: MutableList<SAnime> = ArrayList(),
        var exhausted: Boolean = false,
    )

    private data class MediaItem(
        val url: String,
        val name: String,
    )

    private class BoardFilter : AnimeFilter.Select<String>("版块", BOARD_NAMES)

    private class SortFilter : AnimeFilter.Select<String>("排序", SORT_NAMES)

    companion object {
        private const val NAME = "KKnow"
        private const val FALLBACK_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val SHARING_PATH = "sharing.3"
        private const val ARCHIVE_PATH = "archive.7"
        private const val OTHER_PATH = "other.5"
        private const val SHARING_FEED_PAGES = 2
        private const val ARCHIVE_FEED_PAGES = 1
        private const val PAGE_SIZE = 20
        private const val MAX_SEARCH_SESSIONS = 12
        private const val MAX_PREVIEWS = 80
        private const val COVER_TRY_COUNT = 4
        private const val FEED_CACHE_TTL_MS = 5 * 60 * 1000L
        private const val DESCRIPTION_LIMIT = 3500
        private const val COVER_PORT = 18949
        private const val IMAGE_TIMEOUT_SECONDS = 45L
        private const val HTML_ACCEPT =
            "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"

        private const val CLOUDFLARE_MESSAGE =
            "KKnow：被 Cloudflare 拦住，请先在 Aniyomi 的 WebView 打开 kknow.cc 完成验证，再回来刷新。"
        private const val LOGIN_MESSAGE =
            "KKnow：当前内容需要登录或权限不足。请点右上角在 WebView 打开 kknow.cc 登录后重试。"
        private const val SEARCH_SECURITY_MESSAGE =
            "KKnow：站内搜索验证失败。请先在 WebView 打开 kknow.cc 完成验证并试一次搜索，再回来重试。"

        private val THREAD_PATH_REGEX = Regex("""/threads/([^/?#]+)""")
        private val FORUM_PATH_REGEX = Regex("""/forums/[^/]+\.(\d+)""")
        private val PAGE_PATH_REGEX = Regex("""/page-(\d+)""")
        private val SEARCH_PAGE_REGEX = Regex("""[?&]page=(\d+)""")
        private val COUNT_REGEX = Regex("""([0-9]+(?:\.[0-9]+)?)\s*([KkMm]?)""")
        private val VIDEO_REGEX = Regex(
            """\.(?:mp4|webm|mov|m4v|m3u8)(?:[?#].*)?$""",
            RegexOption.IGNORE_CASE,
        )
        private val VIDEO_EXTENSIONS = setOf("mp4", "webm", "mov", "m4v", "m3u8")

        private val BOARD_NAMES = arrayOf("全部版块", "Sharing", "Archive", "Other")
        private val BOARD_IDS = intArrayOf(0, 3, 7, 5)
        private val SORT_NAMES = arrayOf("最近更新", "回复最多", "搜索相关度")
        private val SORT_VALUES = arrayOf("date", "replies", "relevance")
    }
}
