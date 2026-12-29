package eu.kanade.tachiyomi.animeextension.all.southplus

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
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * 南+ (South Plus) 论坛只读浏览源。
 *
 * - 列表 / 搜索 / 帖子详情 / 首帖图片和 GIF 预览；网盘和附件不在插件里下载。
 * - 论坛板块需要会员登录。登录态由 Aniyomi 的 WebView 与扩展共享 CookieManager：
 *   在 WebView 打开南+ 并登录，再回来刷新即可。
 * - 站点会把登录会话和 User-Agent 绑定，所以请求必须使用与内置 WebView 相同的 UA。
 * - 顶部「热门 / 最近更新」读取免空 + 网赚资源区各子版块按发帖时间排列的主题，只保留近一周内新发布的帖子，
 *   再在本地按回复数 / 最后回复时间排序。不按「最后回复」筛选，避免老帖被顶起来就混进榜单；
 *   逐子版块读取也不会出现全站搜索过滤后整页为空的问题。网赚区发帖量很大，只取每个子版块最新 2 页。
 * - 列表封面走本机图片代理：列表先返回，由 Aniyomi 的图片加载器按需访问代理，
 *   代理再异步读取帖子首图并回传，因此信息流不用等 50 个详情页。
 */
@Source
class SouthPlus(
    override val lang: String,
    override val id: Long,
) : AniSource() {

    override val name = "南+"
    override val baseUrl = "https://www.south-plus.net"
    override val supportsLatest = true

    /** 站点要求登录会话与 WebView 的 UA 一致；默认 UA 从系统 WebView 获取。 */
    private val webViewUserAgent: String by lazy {
        runCatching { WebSettings.getDefaultUserAgent(applicationContext) }
            .getOrDefault(FALLBACK_USER_AGENT)
    }

    /** 直连：系统 DNS 对 south-plus.net 返回被污染的假 IP，统一改为 Cloudflare 边缘（imageClient 由 client 派生，自动继承）。 */
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = dns(SouthPlusDns)

    /** 图片代理单独用较短超时，避免一个慢封面长时间占着加载状态。 */
    private val imageClient: OkHttpClient by lazy {
        client.newBuilder()
            .callTimeout(IMAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    /**
     * 信息流里的封面只是本机 URL，Coil 真正显示时才来访问。
     * 代理收到请求后抓帖子首图并返回图片字节，实现列表异步补封面。
     */
    private val imageServer by lazy {
        ImageServerManager(
            client = imageClient,
            userAgent = webViewUserAgent,
            referer = "$baseUrl/",
            preferredPort = COVER_PORT,
            maxCacheEntries = 4,
            transform = ::coverBytes,
            validateRemote = { it.startsWith("$baseUrl/read.php?tid-") },
        )
    }

    init {
        runCatching { imageServer.ensureStarted() }
    }

    private val searchHeaders: Headers by lazy {
        headers.newBuilder()
            .set("Referer", "$baseUrl/search.php")
            .build()
    }

    /** 每次新的搜索都会生成独立的 sid，按条件分开保存，避免顶部 tab 和搜索页互相覆盖。 */
    private val searchSessions = mutableMapOf<String, String>()
    private val searchMutex = Mutex()
    private var lastSearchAt = 0L

    /** 热门/最近更新使用逐版块周榜归并，避免全站搜索过滤后出现空页。 */
    private val feedMutex = Mutex()
    private val feedSessions = mutableMapOf<String, FeedSession>()

    /** 带版块筛选的搜索结果按已过滤的条目重新分页；站点页号和实际页号不再一一对应。 */
    private val filteredSearchSessions = mutableMapOf<String, FilteredSearchSession>()

    // ============================== 列表 ==============================

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", webViewUserAgent)
        .set("Referer", "$baseUrl/")
        .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .set("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("热门/最近更新 = 免空资源区各子版块近一周新帖 + 网赚资源区各子版块最新约 2 页（都按回复数/最后回复排序，不含被顶起来的老帖）；搜索页选免空/网赚资源区时也会合并筛选其子版块。"),
        BoardFilter(),
        SortFilter(),
        TimeFilter(),
    )

    override suspend fun getPopularAnime(page: Int): AnimesPage =
        resourceFeedPage(page, "replies")

    override suspend fun getLatestUpdates(page: Int): AnimesPage =
        resourceFeedPage(page, "lastpost")

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val board = boardOf(filters)
        val sort = sortOf(filters)
        val time = timeOf(filters)
        val keyword = query.trim()
        val useSearch = keyword.isNotEmpty() || time != "all"

        if (useSearch) {
            return searchPage(page, keyword, board, time, sort, boardFilter(board))
        }

        if (board == 0) {
            if (page > 1) return AnimesPage(emptyList(), false)
            return AnimesPage(parseThreadRows(getDocument(search2Url(sort))), false)
        }

        val document = getDocument(boardUrl(board, sort, page))
        return AnimesPage(parseThreadRows(document), hasNextBoardPage(document, board, page))
    }

    private suspend fun searchPage(
        page: Int,
        keyword: String,
        board: Int,
        time: String,
        sort: String,
        filterBoardIds: Set<Int>? = null,
    ): AnimesPage {
        val searchBoard = if (filterBoardIds == null) board else 0
        val key = "$keyword\u0000$searchBoard\u0000$time\u0000$sort\u0000${filterBoardIds?.joinToString(",")}"
        val form = FormBody.Builder()
            .add("step", "2")
            .add("keyword", keyword)
            .add("method", "OR")
            .add("sch_area", "0")
            .add("f_fid", if (searchBoard == 0) "all" else searchBoard.toString())
            .add("sch_time", time)
            .add("orderway", sort)
            .add("asc", "DESC")
            .add("submit", "提 交")
            .build()

        if (filterBoardIds != null) {
            return filteredSearchPage(page, key, form, filterBoardIds)
        }

        val document = if (page <= 1) {
            submitSearch(key, form)
        } else {
            val prefix = searchSessions[key]
                ?: throw Exception("南+：搜索会话已过期，请返回第一页重新搜索。")
            getDocument("$prefix$page.html", searchHeaders)
        }

        val pagination = parseSearchPagination(document)
        pagination.prefix?.let {
            if (searchSessions.size >= MAX_SEARCH_SESSIONS && !searchSessions.containsKey(key)) {
                searchSessions.keys.firstOrNull()?.let { searchSessions.remove(it) }
            }
            searchSessions[key] = it
        }
        return AnimesPage(parseThreadRows(document), page < pagination.maxPage)
    }

    /**
     * 热门/最近更新：逐个子版块读取按发帖时间排序的主题，保留近一周内新发布的帖子，
     * 再按回复数或最后回复时间排序。这样不会把被顶起来的老帖算进来，
     * 也不会因为全站搜索里茶馆/求物占绝大多数而出现整页被筛空的情况。
     * 免空区最多翻 10 页以覆盖完整一周；网赚区发帖量很大，每个子版块最多翻 2 页，避免一次刷新请求几十页。
     */
    private suspend fun resourceFeedPage(page: Int, sort: String): AnimesPage = feedMutex.withLock {
        val key = "resource-$sort"
        val session = if (page <= 1) {
            newFeedSession(sort).also { rememberFeedSession(key, it) }
        } else {
            feedSessions[key] ?: newFeedSession(sort).also { rememberFeedSession(key, it) }
        }
        feedPageFromSession(session, page)
    }

    private fun newFeedSession(sort: String): FeedSession = FeedSession(sort)

    private fun rememberFeedSession(key: String, session: FeedSession) {
        if (feedSessions.size >= MAX_FEED_SESSIONS && !feedSessions.containsKey(key)) {
            feedSessions.keys.firstOrNull()?.let(feedSessions::remove)
        }
        feedSessions[key] = session
    }

    private suspend fun feedPageFromSession(session: FeedSession, page: Int): AnimesPage {
        ensureFeedLoaded(session)
        val end = page * PAGE_SIZE
        val start = (page - 1) * PAGE_SIZE
        if (start >= session.items.size) return AnimesPage(emptyList(), false)
        val items = session.items
            .subList(start, minOf(end, session.items.size))
            .map { it.anime }
        return AnimesPage(items, session.items.size > end)
    }

    private suspend fun ensureFeedLoaded(session: FeedSession) {
        if (session.loaded) return
        val cutoff = feedCutoffDate()
        val entries = coroutineScope {
            RESOURCE_FEED_BOARDS.map { board ->
                async { collectBoardFeed(board, cutoff) }
            }
        }.awaitAll().flatten()

        for (entry in entries.sortedWith { a, b -> compareFeedEntries(session.sort, a, b) }) {
            if (session.queuedTids.add(entry.tid)) session.items.add(entry)
        }
        session.loaded = true
    }

    /**
     * 按发帖时间顺序翻版块，直到这一页的普通主题已经早于一周前。
     * 置顶主题（headtopic_1/2/3）不按时间排序，其中 2/3 是公告，直接跳过；
     * 1 仍然可能是正常的近一周新帖，只按发帖日期过滤，不参与「是否翻到底」的判断。
     */
    private suspend fun collectBoardFeed(board: FeedBoard, cutoff: String): List<FeedEntry> {
        val result = ArrayList<FeedEntry>()
        var page = 1
        while (page <= board.maxPages) {
            val document = getDocument(boardDateUrl(board.id, page))
            val entries = parseFeedRows(document, board)
            result += entries.filter { it.postDate >= cutoff }
            val normalDates = entries.filterNot { it.highlighted }.map { it.postDate }
            val stopDates = normalDates.ifEmpty { entries.map { it.postDate } }
            val maxPage = parseBoardMaxPage(document, board.id)
            if (page >= maxPage || stopDates.isEmpty() || stopDates.min() < cutoff) break
            page++
        }
        return result
    }

    private fun feedCutoffDate(): String {
        val format = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        format.timeZone = TimeZone.getTimeZone("Asia/Shanghai")
        return format.format(Date(System.currentTimeMillis() - FEED_WINDOW_MS))
    }

    private suspend fun filteredSearchPage(
        page: Int,
        key: String,
        form: FormBody,
        filterBoardIds: Set<Int>,
    ): AnimesPage {
        val session = if (page <= 1) {
            startFilteredSearch(key, form, filterBoardIds)
        } else {
            filteredSearchSessions[key]
                ?: startFilteredSearch(key, form, filterBoardIds)
        }

        val end = page * PAGE_SIZE
        while (session.items.size <= end && !session.exhausted) {
            val prefix = session.prefix
            if (prefix == null || session.nextSitePage > session.maxPage) {
                session.exhausted = true
                break
            }
            val sitePage = session.nextSitePage
            val document = getDocument("$prefix$sitePage.html", searchHeaders)
            val pagination = parseSearchPagination(document)
            if (pagination.maxPage > session.maxPage) session.maxPage = pagination.maxPage
            session.add(parseThreadRows(document, filterBoardIds))
            session.nextSitePage = sitePage + 1
            if (sitePage >= session.maxPage) session.exhausted = true
        }

        val start = (page - 1) * PAGE_SIZE
        if (start >= session.items.size) return AnimesPage(emptyList(), false)
        val items = session.items.subList(start, minOf(end, session.items.size))
        return AnimesPage(items, session.items.size > end)
    }

    /** 第一页会新建搜索；如果翻页时本地会话已经丢失，则重新搜索并从第一页补到目标页。 */
    private suspend fun startFilteredSearch(
        key: String,
        form: FormBody,
        filterBoardIds: Set<Int>,
    ): FilteredSearchSession {
        val document = submitSearch(key, form)
        val pagination = parseSearchPagination(document)
        val session = FilteredSearchSession(
            prefix = pagination.prefix,
            maxPage = maxOf(1, pagination.maxPage),
        )
        session.add(parseThreadRows(document, filterBoardIds))
        if (filteredSearchSessions.size >= MAX_SEARCH_SESSIONS && !filteredSearchSessions.containsKey(key)) {
            filteredSearchSessions.keys.firstOrNull()?.let(filteredSearchSessions::remove)
        }
        filteredSearchSessions[key] = session
        return session
    }

    private suspend fun submitSearch(key: String, form: FormBody): Document = searchMutex.withLock {
        val wait = SEARCH_INTERVAL_MS - (System.currentTimeMillis() - lastSearchAt)
        if (wait > 0) delay(wait)
        val document = searchDocument(form)
        lastSearchAt = System.currentTimeMillis()
        // 第一页之后的 URL 需要 sid 前缀；先清掉旧值，等解析分页时写入。
        searchSessions.remove(key)
        document
    }

    private fun parseThreadRows(
        document: Document,
        filterBoardIds: Set<Int>? = null,
    ): List<SAnime> {
        val result = ArrayList<SAnime>()
        val seen = HashSet<String>()
        for (row in document.select("tr.tr3")) {
            if (row.selectFirst("img[src*='headtopic_2'], img[src*='headtopic_3']") != null) continue

            val boardLink = row.select("a[href*='thread.php?fid-']")
                .firstOrNull { it.text().isNotBlank() }
            if (filterBoardIds != null) {
                val boardId = boardLink?.attr("href")?.let {
                    FID_REGEX.find(it)?.groupValues?.get(1)?.toIntOrNull()
                }
                if (boardId == null || boardId !in filterBoardIds) continue
            }

            val link = row.selectFirst("h3 a[href*='read.php?tid-']")
                ?: row.select("th a[href*='read.php?tid-']")
                    .firstOrNull { it.text().isNotBlank() }
                ?: continue
            val id = TID_REGEX.find(link.attr("href"))?.groupValues?.get(1) ?: continue
            if (!seen.add(id)) continue

            val board = boardLink?.text()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            val author = row.selectFirst("a[href*='u.php'][href*='show-uid']")
                ?.text()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }

            result.add(
                SAnime.create().apply {
                    url = "/read.php?tid-$id.html"
                    title = link.text().trim().ifBlank { "南+ #$id" }
                    thumbnail_url = coverUrl(id)
                    this.author = author
                    genre = board
                    description = board?.let { "南+ · $it" }
                    status = SAnime.COMPLETED
                    update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
                    initialized = false
                },
            )
        }
        return result
    }

    /** 解析版块榜单里的普通主题行；置顶/公告行不参与排序和归并。 */
    private fun parseFeedRows(document: Document, board: FeedBoard): List<FeedEntry> {
        val result = ArrayList<FeedEntry>()
        val seen = HashSet<String>()
        for (row in document.select("tr.tr3")) {
            if (row.selectFirst("img[src*='headtopic_2'], img[src*='headtopic_3']") != null) continue

            val link = row.selectFirst("h3 a[href*='read.php?tid-']")
                ?: row.select("th a[href*='read.php?tid-']")
                    .firstOrNull { it.text().isNotBlank() }
                ?: continue
            val id = TID_REGEX.find(link.attr("href"))?.groupValues?.get(1) ?: continue
            if (!seen.add(id)) continue

            val author = row.selectFirst("a[href*='u.php'][href*='show-uid']")
                ?.text()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            val postDate = row.selectFirst("a[href*='u.php'][href*='show-uid']")
                ?.parent()
                ?.selectFirst("div.f10.gray2")
                ?.text()
                ?.trim()
                ?.let { DATE_REGEX.find(it)?.value }
                ?: continue
            val counts = row.selectFirst("td.tal.y-style.f10")
                ?.text()
                .orEmpty()
            val replies = COUNTS_REGEX.find(counts)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val lastPost = row.select("td").lastOrNull()
                ?.text()
                .let { LAST_POST_REGEX.find(it.orEmpty())?.value }
                .orEmpty()

            result.add(
                FeedEntry(
                    tid = id,
                    anime = SAnime.create().apply {
                        url = "/read.php?tid-$id.html"
                        title = link.text().trim().ifBlank { "南+ #$id" }
                        thumbnail_url = coverUrl(id)
                        this.author = author
                        genre = board.name
                        description = "南+ · ${board.name}"
                        status = SAnime.COMPLETED
                        update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
                        initialized = false
                    },
                    replies = replies,
                    lastPost = lastPost,
                    postDate = postDate,
                    highlighted = row.selectFirst("img[src*='headtopic_1']") != null,
                ),
            )
        }
        return result
    }

    // ============================== 详情 / 剧集 ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val id = tidOf(anime.url)
        val document = getDocument(threadUrl(id))
        val newAnime = if (fetchDetails) parseThreadAnime(document, id) else anime
        val newEpisodes = if (fetchEpisodes) parseThreadEpisodes(document) else episodes
        return SAnimeUpdate(newAnime, newEpisodes)
    }

    private fun parseThreadAnime(document: Document, id: String): SAnime {
        val content = document.selectFirst("div.tpc_content")
            ?: throw Exception("南+：帖子正文解析失败（可能无权访问或帖子已删除）")
        val title = document.selectFirst("h1#subject_tpc")
            ?.text()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: document.title().substringBefore("|").trim().ifBlank { "南+ #$id" }

        val breadcrumbs = document.selectFirst("#breadcrumbs")
        val categories = breadcrumbs?.select("a.crumbs-item")
            ?.map { it.text().trim() }
            ?.filter { it.isNotEmpty() && it != "南+ South Plus" }
            ?.distinct()
            .orEmpty()
        val author = authorOf(document)
        val published = document.selectFirst("#td_tpc .tiptop .gray")
            ?.text()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val images = imageUrls(content)
        val rawBody = plainText(content.html())
        val body = if (rawBody.length > DESCRIPTION_LIMIT) {
            rawBody.take(DESCRIPTION_LIMIT) + "…"
        } else {
            rawBody
        }

        val description = buildString {
            if (categories.isNotEmpty()) append("板块：").append(categories.joinToString(" / ")).append('\n')
            if (!author.isNullOrBlank()) append("作者：").append(author).append('\n')
            if (published != null) append("发布：").append(published).append('\n')
            if (isNotEmpty()) append('\n')
            append(body.ifBlank { "（正文为空，可能只有图片或附件。）" })
            append("\n\n原帖：").append(threadUrl(id))
            append("\n（图片 / GIF 已列在剧集；网盘链接和附件请点右上角在 WebView 打开原帖，登录或购买后查看。）")
        }

        return SAnime.create().apply {
            url = "/read.php?tid-$id.html"
            this.title = title
            this.author = author
            genre = categories.joinToString(", ").ifBlank { null }
            thumbnail_url = images.firstOrNull()
            this.description = description
            status = SAnime.COMPLETED
            update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
        }
    }

    private fun parseThreadEpisodes(document: Document): List<SEpisode> {
        val content = document.selectFirst("div.tpc_content") ?: return emptyList()
        return mediaUrls(content).mapIndexed { index, url ->
            SEpisode.create().apply {
                this.url = url
                name = mediaName(url, index + 1)
                episode_number = (index + 1).toFloat()
                scanlator = NAME
            }
        }.sortedByDescending { it.episode_number }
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

    private suspend fun getDocument(url: String, requestHeaders: Headers = headers): Document {
        val response = client.get(
            url,
            requestHeaders,
            cacheControl = CacheControl.FORCE_NETWORK,
            ensureSuccess = false,
        )
        return response.toDocument()
    }

    private suspend fun searchDocument(form: FormBody): Document {
        val response = client.post(
            "$baseUrl/search.php?",
            searchHeaders,
            form,
            ensureSuccess = false,
        )
        return response.toDocument()
    }

    private fun Response.toDocument(): Document = use { response ->
        if (!response.isSuccessful) throw Exception("南+：HTTP ${response.code}")
        val document = response.asJsoup()
        checkPage(document)
        document
    }

    private fun checkPage(document: Document) {
        val title = document.title()
        if (title.contains("Just a moment", ignoreCase = true) ||
            title.contains("Attention Required", ignoreCase = true) ||
            document.selectFirst("form#challenge-form") != null
        ) {
            throw Exception(CLOUDFLARE_MESSAGE)
        }

        // 登录后的页头一定带「退出」；没有就说明当前请求没有带上有效登录态。
        if (document.selectFirst("a[href*='action-quit']") == null) {
            throw Exception(LOGIN_MESSAGE)
        }

        val text = document.text()
        if (text.contains("10秒内只能进行一次搜索")) {
            throw Exception("南+：搜索太频繁，站点限制每 10 秒只能搜索一次，稍后再试。")
        }
        if (text.contains("不能使用搜索功能")) {
            throw Exception("南+：当前账号没有搜索权限，无法加载热门/最近更新，也无法使用搜索筛选。")
        }
        if (text.contains("您没有权限") || text.contains("只有注册会员才能进入")) {
            throw Exception("南+：当前账号无权访问这个板块或帖子。")
        }
    }

    // ============================== 解析工具 ==============================

    private fun authorOf(document: Document): String? =
        document.select("th.r_two a[href*='u.php']")
            .map { it.text().trim() }
            .firstOrNull { it.isNotEmpty() && it !in AUTHOR_LINK_LABELS }

    private fun imageUrls(content: Element): List<String> {
        val urls = ArrayList<String>()
        for (image in content.select("img")) {
            val raw = image.attr("data-original-src")
                .ifBlank { image.attr("data-src") }
                .ifBlank { image.attr("src") }
            val url = absoluteUrl(raw) ?: continue
            if (isSmiley(url)) continue
            urls.add(url)
        }
        return urls.distinct()
    }

    private fun mediaUrls(content: Element): List<String> {
        val urls = LinkedHashSet<String>()
        for (image in content.select("img")) {
            val raw = image.attr("data-original-src")
                .ifBlank { image.attr("data-src") }
                .ifBlank { image.attr("src") }
            val url = absoluteUrl(raw) ?: continue
            if (isSmiley(url)) continue
            urls.add(url)
        }
        for (link in content.select("a[href]")) {
            val url = absoluteUrl(link.attr("href")) ?: continue
            if (VIDEO_REGEX.containsMatchIn(url)) urls.add(url)
        }
        for (source in content.select("video[src], video source[src]")) {
            val url = absoluteUrl(source.attr("src")) ?: continue
            urls.add(url)
        }
        return urls.take(MAX_PREVIEWS)
    }

    private fun absoluteUrl(raw: String): String? {
        val value = raw.trim().removePrefix("./")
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
            value.startsWith("images/") || value.startsWith("static/") || value.startsWith("js/") -> null
            else -> "$baseUrl/$value"
        }
    }

    private fun isSmiley(url: String): Boolean =
        url.contains("/post/smile/", ignoreCase = true) ||
            url.contains("smallface", ignoreCase = true) ||
            url.contains("smiley", ignoreCase = true)

    private fun mediaName(url: String, index: Int): String = when {
        url.contains(".gif", ignoreCase = true) -> "动图 $index"
        VIDEO_REGEX.containsMatchIn(url) -> "视频 $index"
        else -> "图片 $index"
    }

    private fun mediaHeaders(url: String): Headers {
        if (!url.contains("south-plus.net", ignoreCase = true)) return headers
        val cookie = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull().orEmpty()
        if (cookie.isBlank()) return headers
        return headers.newBuilder().set("Cookie", cookie).build()
    }

    private fun coverUrl(tid: String): String? =
        runCatching { imageServer.urlFor(threadUrl(tid)) }.getOrNull()

    /** 图片代理把帖子页 HTML 交给这里，提取首帖第一张非表情图并取回图片字节。 */
    private fun coverBytes(htmlBytes: ByteArray): ByteArray? {
        val document = Jsoup.parse(String(htmlBytes, Charsets.UTF_8), baseUrl)
        val content = document.selectFirst("div.tpc_content") ?: return null
        val imageUrl = imageUrls(content).firstOrNull() ?: return null
        return fetchImageBytes(imageUrl)
    }

    private fun fetchImageBytes(url: String): ByteArray? = runCatching {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", webViewUserAgent)
            .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
            .header("Referer", "$baseUrl/")
            .build()
        imageClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val bytes = response.body.bytes()
            bytes.takeIf(::looksLikeImage)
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

    private fun plainText(html: String): String {
        val text = runCatching {
            Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY).toString()
        }.getOrDefault(html)
        return text
            .replace('\u00A0', ' ')
            .lines()
            .joinToString("\n") { it.trim() }
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
    }

    private data class SearchPagination(val maxPage: Int, val prefix: String?)

    private fun parseSearchPagination(document: Document): SearchPagination {
        var maxPage = 0
        var prefix: String? = null
        for (link in document.select("a[href*='search.php'][href*='-page-']")) {
            val href = link.absUrl("href").ifBlank { link.attr("href") }
            val page = SEARCH_PAGE_REGEX.find(href)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            if (page > maxPage) maxPage = page
            if (prefix == null) {
                val marker = href.indexOf("-page-")
                if (marker > 0) {
                    val pageStart = marker + "-page-".length
                    val pageEnd = href.indexOf(".html", pageStart)
                    if (pageEnd > pageStart) prefix = href.substring(0, pageStart)
                }
            }
        }
        return SearchPagination(maxPage, prefix)
    }

    private fun parseBoardMaxPage(document: Document, board: Int): Int {
        var maxPage = 0
        for (link in document.select("a[href]")) {
            val href = link.attr("href")
            if (!href.contains("thread.php")) continue
            if (FID_REGEX.find(href)?.groupValues?.get(1)?.toIntOrNull() != board) continue
            val page = PAGE_REGEX.find(href)?.groupValues?.get(1)?.toIntOrNull()
                ?: PAGE_QUERY_REGEX.find(href)?.groupValues?.get(1)?.toIntOrNull()
                ?: continue
            if (page > maxPage) maxPage = page
        }
        return maxPage
    }

    private fun hasNextBoardPage(document: Document, board: Int, page: Int): Boolean {
        var maxPage = 0
        for (link in document.select("a[href]")) {
            val href = link.attr("href")
            if (!href.contains("fid-$board")) continue
            val pageNumber = PAGE_REGEX.find(href)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            if (pageNumber > maxPage) maxPage = pageNumber
        }
        return page < maxPage
    }

    private fun tidOf(url: String): String {
        TID_REGEX.find(url)?.let { return it.groupValues[1] }
        TID_QUERY_REGEX.find(url)?.let { return it.groupValues[1] }
        throw Exception("南+：无效的帖子地址")
    }

    private fun boardOf(filters: AnimeFilterList): Int {
        val state = filters.filterIsInstance<BoardFilter>().firstOrNull()?.state ?: 0
        return BOARD_IDS.getOrNull(state) ?: 0
    }

    /** 站点搜索不展开父版块；资源区大类按子版块结果过滤。 */
    private fun boardFilter(board: Int): Set<Int>? = when (board) {
        RESOURCE_BOARD -> RESOURCE_BOARD_IDS
        NET_BOARD -> NET_BOARD_IDS
        else -> null
    }

    private fun compareFeedEntries(sort: String, a: FeedEntry, b: FeedEntry): Int {
        val primary = if (sort == "replies") {
            b.replies.compareTo(a.replies)
        } else {
            b.lastPost.compareTo(a.lastPost)
        }
        if (primary != 0) return primary
        val secondary = if (sort == "replies") {
            b.lastPost.compareTo(a.lastPost)
        } else {
            b.replies.compareTo(a.replies)
        }
        return if (secondary != 0) secondary else a.tid.compareTo(b.tid)
    }

    private fun sortOf(filters: AnimeFilterList): String {
        val state = filters.filterIsInstance<SortFilter>().firstOrNull()?.state ?: 0
        return SORT_VALUES.getOrNull(state) ?: "postdate"
    }

    private fun timeOf(filters: AnimeFilterList): String {
        val state = filters.filterIsInstance<TimeFilter>().firstOrNull()?.state ?: 0
        return TIME_VALUES.getOrNull(state) ?: "all"
    }

    private fun search2Url(sort: String): String =
        "$baseUrl/search2.php?orderway-$sort-asc-desc-newatc-1.html"

    private fun boardUrl(board: Int, sort: String, page: Int): String =
        "$baseUrl/thread.php?fid-$board-orderway-$sort-page-$page.html"

    private fun boardDateUrl(board: Int, page: Int): String =
        "$baseUrl/thread.php?fid-$board-orderway-postdate-asc-desc-page-$page.html"

    private fun threadUrl(id: String): String = "$baseUrl/read.php?tid-$id.html"

    private data class FeedBoard(val id: Int, val name: String, val maxPages: Int)

    private data class FeedEntry(
        val tid: String,
        val anime: SAnime,
        val replies: Int,
        val lastPost: String,
        val postDate: String,
        val highlighted: Boolean,
    )

    private class FeedSession(
        val sort: String,
    ) {
        val items = ArrayList<FeedEntry>()
        val queuedTids = HashSet<String>()
        var loaded = false
    }

    private class FilteredSearchSession(
        val prefix: String?,
        var maxPage: Int,
    ) {
        val items = ArrayList<SAnime>()
        val tids = HashSet<String>()
        var nextSitePage = 2
        var exhausted = prefix == null || maxPage <= 1

        fun add(entries: List<SAnime>) {
            for (entry in entries) {
                val tid = TID_REGEX.find(entry.url)?.groupValues?.get(1) ?: continue
                if (tids.add(tid)) items.add(entry)
            }
        }
    }

    private class BoardFilter : AnimeFilter.Select<String>("板块", BOARD_NAMES)

    private class SortFilter : AnimeFilter.Select<String>("排序", SORT_NAMES)

    private class TimeFilter : AnimeFilter.Select<String>("时间", TIME_NAMES)

    companion object {
        private const val NAME = "南+"
        private const val FALLBACK_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val DESCRIPTION_LIMIT = 2500
        private const val MAX_PREVIEWS = 80
        private const val RESOURCE_BOARD = 13
        private const val FEED_WINDOW_MS = 7L * 24 * 60 * 60 * 1000
        private const val FEED_PAGES_PER_BOARD = 10
        // 网赚区一周有上千个新帖，全量抓会一次请求几十页，只取最新 2 页。
        private const val NET_FEED_PAGES_PER_BOARD = 2
        private const val PAGE_SIZE = 50
        private const val SEARCH_INTERVAL_MS = 10_500L
        private const val MAX_SEARCH_SESSIONS = 12
        private const val MAX_FEED_SESSIONS = 6
        private const val NET_BOARD = 170
        private const val COVER_PORT = 18947
        private const val IMAGE_TIMEOUT_SECONDS = 45L

        private const val LOGIN_MESSAGE =
            "南+：还没有登录。请点右上角在 WebView 打开南+并登录（扩展会共用该登录状态），然后回来刷新。"
        private const val CLOUDFLARE_MESSAGE =
            "南+：被 Cloudflare 拦住，请先在 Aniyomi 的 WebView 打开南+完成验证，再回来刷新。"

        private val TID_REGEX = Regex("tid-(\\d+)")
        private val TID_QUERY_REGEX = Regex("tid=(\\d+)")
        private val FID_REGEX = Regex("fid-(\\d+)")
        private val PAGE_REGEX = Regex("-page-(\\d+)")
        private val PAGE_QUERY_REGEX = Regex("[?&]page=(\\d+)")
        private val SEARCH_PAGE_REGEX = Regex("-page-(\\d+)\\.html")
        private val COUNTS_REGEX = Regex("(\\d+)\\s*/\\s*(\\d+)")
        private val DATE_REGEX = Regex("\\d{4}-\\d{2}-\\d{2}")
        private val LAST_POST_REGEX = Regex("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}")
        private val VIDEO_REGEX = Regex("""\.(?:mp4|webm|m3u8)(?:[?#].*)?$""", RegexOption.IGNORE_CASE)
        private val AUTHOR_LINK_LABELS = setOf("作者资料", "发送短消息", "加为好友", "使用道具")

        private val RESOURCE_FEED_BOARDS = listOf(
            FeedBoard(14, "CG资源", FEED_PAGES_PER_BOARD),
            FeedBoard(128, "同人音声", FEED_PAGES_PER_BOARD),
            FeedBoard(4, "实用动画", FEED_PAGES_PER_BOARD),
            FeedBoard(73, "高清里番", FEED_PAGES_PER_BOARD),
            FeedBoard(5, "实用漫画", FEED_PAGES_PER_BOARD),
            FeedBoard(6, "游戏资源", FEED_PAGES_PER_BOARD),
            FeedBoard(201, "COSPLAY", FEED_PAGES_PER_BOARD),
            FeedBoard(221, "GALGAME汉化区", FEED_PAGES_PER_BOARD),
            FeedBoard(171, "网赚·CG资源", NET_FEED_PAGES_PER_BOARD),
            FeedBoard(172, "网赚·实用动画", NET_FEED_PAGES_PER_BOARD),
            FeedBoard(173, "网赚·实用漫画", NET_FEED_PAGES_PER_BOARD),
            FeedBoard(174, "网赚·游戏资源", NET_FEED_PAGES_PER_BOARD),
        )

        private val RESOURCE_BOARD_IDS = setOf(
            13,
            14, 128, 4, 73, 5, 109, 6, 201, 221, 222,
        )
        private val NET_BOARD_IDS = setOf(170, 171, 172, 173, 174)

        private val BOARD_NAMES = arrayOf(
            "全部版块",
            "免空资源区（各分区最新）",
            "CG资源", "同人音声", "实用动画", "高清里番", "实用漫画", "游戏资源", "COSPLAY",
            "GALGAME汉化区",
            "网赚资源区", "网赚·CG资源", "网赚·实用动画", "网赚·实用漫画", "网赚·游戏资源",
            "询问&求物", "茶馆", "茶楼", "AI交流", "ACG交流", "轻小说", "自扫小说图源区", "原创绘画", "原创小说区",
            "蜜柑计划", "事务受理",
            "C108 会场", "C108 同人志&CG",
            "C107 会场", "C107 同人志&CG",
            "C106 会场", "C106 同人志&CG",
            "C105 会场", "C105 同人志&CG",
            "C104 会场", "C104 同人志&CG",
            "C103 会场",
            "サンクリ", "Comic1☆", "其他同人志", "一般漫画", "例大祭&紅楼夢", "汉化本发布", "旧物仓库",
        )
        private val BOARD_IDS = intArrayOf(
            0, 13,
            14, 128, 4, 73, 5, 6, 201,
            221,
            170, 171, 172, 173, 174,
            48, 9, 188, 208, 8, 12, 83, 17, 195,
            124, 2,
            229, 230,
            226, 227,
            223, 224,
            136, 219,
            107, 216,
            218,
            44, 46, 47, 16, 45, 36, 43,
        )

        private val SORT_NAMES = arrayOf("最新发帖", "最后回复", "回复最多", "浏览最多")
        private val SORT_VALUES = arrayOf("postdate", "lastpost", "replies", "hits")

        private val TIME_NAMES = arrayOf("不限时间", "最新主题", "1天内", "1周内", "1个月内", "3个月内", "1年内")
        private val TIME_VALUES = arrayOf("all", "newatc", "86400", "604800", "2592000", "7776000", "31536000")
    }
}
