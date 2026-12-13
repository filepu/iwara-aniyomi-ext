package eu.kanade.tachiyomi.extension.zh.civitai

import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import keiyoushi.annotation.Source
import keiyoushi.utils.firstInstanceOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder

/**
 * Civitai 图集（默认 civitai.red 镜像）。
 *
 * 接口实测（2026-12）：
 *  - `/api/v1/images` 的 `page` 参数是假的，热门/最新每页都返回同一批，翻页只能用 `cursor`。
 *  - `/api/v1/images` 不支持关键词搜索，搜索改走 `/api/v1/models?query=`（模型）或 `?username=`（作者）。
 *  - 单条/同帖查询必须带 `nsfw=X`，否则 NSFW 作品返回空。
 *
 * 一条作品 = 一个帖子的图集；剧集 = 1 章；页面 = 帖子里的全部图片。
 */
@Source
abstract class Civitai : HttpSource() {

    override val supportsLatest: Boolean get() = true

    // civitai.red 的 TLS 握手经常被中途掐断：强制 HTTP/1.1、每次新建连接、失败重试
    override val client: OkHttpClient = network.client.newBuilder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .addInterceptor(RetryInterceptor())
        .build()

    private class RetryInterceptor : Interceptor {
        private var lastRequestAt = 0L

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request().newBuilder()
                .header("Connection", "close")
                .build()
            var attempt = 0
            while (true) {
                attempt++
                // 串行化并限速，避免详情/章节并发请求被中间盒掐断
                synchronized(this) {
                    val wait = MIN_INTERVAL_MS - (System.currentTimeMillis() - lastRequestAt)
                    if (wait > 0) Thread.sleep(wait)
                    lastRequestAt = System.currentTimeMillis()
                }
                try {
                    return chain.proceed(request)
                } catch (e: IOException) {
                    if (attempt >= 4) throw e
                    Thread.sleep(1000L * attempt)
                }
            }
        }
    }

    // cursor 链：key -> 每页的 nextCursor（chain[i] 是第 i+1 页之后要用的 cursor）
    private val cursorChains = HashMap<String, MutableList<String>>()
    private var pendingKey: String? = null
    private var pendingPage: Int = 1

    // ============================== 列表 ==============================

    override fun popularMangaRequest(page: Int): Request = GET(feedUrl(page, "Most Reactions", "Week"), headers)

    override fun popularMangaParse(response: Response): MangasPage = parseList(response)

    override fun latestUpdatesRequest(page: Int): Request = GET(feedUrl(page, "Newest", "AllTime"), headers)

    override fun latestUpdatesParse(response: Response): MangasPage = parseList(response)

    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        val q = query.trim()
        val mode = filters.firstInstanceOrNull<SearchModeFilter>()?.toUri() ?: "model"
        val url = if (mode == "user") userFeedUrl(page, q) else modelFeedUrl(page, q)
        return GET(url, headers)
    }

    override fun searchMangaParse(response: Response): MangasPage {
        val root = JSONObject(response.body.string())
        return if (response.request.url.toString().contains("/api/v1/models")) {
            parseModels(root)
        } else {
            parseImages(root)
        }
    }

    override fun getFilterList(): FilterList = FilterList(SearchModeFilter())

    private class SearchModeFilter : Filter.Select<String>(
        "搜索范围",
        arrayOf("模型", "作者的作品"),
    ) {
        fun toUri(): String = if (state == 1) "user" else "model"
    }

    // ============================== URL ==============================

    @Synchronized
    private fun feedUrl(page: Int, sort: String, period: String): String {
        val key = "image|$sort|$period"
        val cursor = takeCursor(key, page)
        return buildString {
            append(baseUrl).append("/api/v1/images?limit=").append(PAGE_SIZE)
            append("&type=image")
            append("&sort=").append(enc(sort))
            append("&period=").append(period)
            append("&nsfw=X")
            if (!cursor.isNullOrBlank()) append("&cursor=").append(enc(cursor))
        }
    }

    @Synchronized
    private fun userFeedUrl(page: Int, username: String): String {
        val key = "user|${username.lowercase()}"
        val cursor = takeCursor(key, page)
        return buildString {
            append(baseUrl).append("/api/v1/images?limit=").append(PAGE_SIZE)
            append("&type=image")
            append("&username=").append(enc(username))
            append("&nsfw=X")
            if (!cursor.isNullOrBlank()) append("&cursor=").append(enc(cursor))
        }
    }

    @Synchronized
    private fun modelFeedUrl(page: Int, query: String): String {
        val key = "model|${query.lowercase()}"
        val cursor = takeCursor(key, page)
        return buildString {
            append(baseUrl).append("/api/v1/models?limit=").append(PAGE_SIZE)
            if (query.isNotBlank()) append("&query=").append(enc(query))
            if (!cursor.isNullOrBlank()) append("&cursor=").append(enc(cursor))
        }
    }

    private fun takeCursor(key: String, page: Int): String? {
        pendingKey = key
        pendingPage = page
        val chain = cursorChains.getOrPut(key) { ArrayList() }
        if (page <= 1) chain.clear()
        return if (page <= 1) null else chain.getOrNull(page - 2) ?: chain.lastOrNull()
    }

    @Synchronized
    private fun recordCursor(next: String) {
        val key = pendingKey ?: return
        if (next.isBlank()) return
        val slot = pendingPage - 1
        if (slot < 0) return
        val chain = cursorChains.getOrPut(key) { ArrayList() }
        while (chain.size < slot) chain.add("")
        if (chain.size == slot) chain.add(next) else chain[slot] = next
    }

    private fun parseList(response: Response): MangasPage =
        if (response.request.url.toString().contains("/api/v1/models")) {
            parseModels(JSONObject(response.body.string()))
        } else {
            parseImages(JSONObject(response.body.string()))
        }

    // ============================== 解析：图片流 ==============================

    private fun parseImages(root: JSONObject): MangasPage {
        val items = itemsOf(root)
        val list = ArrayList<SManga>()
        val seenPosts = HashSet<Long>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val postId = item.optLong("postId", 0L)
            if (postId > 0L && !seenPosts.add(postId)) continue
            list.add(toManga(item))
        }
        recordCursor(root.optJSONObject("metadata")?.optString("nextCursor").orEmpty())
        return MangasPage(list, items.length() >= PAGE_SIZE)
    }

    private fun toManga(item: JSONObject): SManga {
        val id = item.optInt("id")
        val user = item.optString("username").ifBlank { "civitai" }
        val prompt = promptOf(item)
        val created = item.optString("createdAt").take(10)
        return SManga.create().apply {
            url = "$baseUrl/api/v1/images?imageId=$id&nsfw=X"
            title = if (prompt.isNotBlank()) prompt.take(60) else "$user · $created"
            thumbnail_url = thumbnailOf(item)
            author = user
            artist = item.optString("baseModel").takeIf { it.isNotBlank() }
            genre = listOfNotNull(
                item.optString("type").takeIf { it.isNotBlank() },
                item.optString("baseModel").takeIf { it.isNotBlank() },
                item.optString("nsfwLevel").takeIf { it.isNotBlank() },
            ).joinToString(", ").ifBlank { null }
            description = describe(item, id, user, prompt, created)
        }
    }

    private fun describe(item: JSONObject, mediaId: Int, user: String, prompt: String, created: String): String =
        buildString {
            append("作者：").append(user).append("\n")
            val w = item.optInt("width")
            val h = item.optInt("height")
            if (w > 0 && h > 0) append("尺寸：").append(w).append("×").append(h).append("\n")
            item.optString("baseModel").takeIf { it.isNotBlank() }
                ?.let { append("模型：").append(it).append("\n") }
            val stats = item.optJSONObject("stats")
            if (stats != null) {
                append("点赞 ").append(stats.optInt("likeCount"))
                append(" · 收藏 ").append(stats.optInt("heartCount"))
                append(" · 评论 ").append(stats.optInt("commentCount")).append("\n")
            }
            if (created.isNotBlank()) append("发布：").append(created).append("\n")
            append("NSFW：").append(item.optString("nsfwLevel").ifBlank { "?" }).append("\n")
            val postId = item.optLong("postId", 0L)
            if (postId > 0L) append("帖子：").append(baseUrl).append("/posts/").append(postId).append("\n")
            if (prompt.isNotBlank()) append("\n提示词：\n").append(prompt).append("\n")
            append("\n网页：").append(baseUrl).append("/images/").append(mediaId)
        }

    // ============================== 解析：模型搜索 ==============================

    private fun parseModels(root: JSONObject): MangasPage {
        val items = itemsOf(root)
        val list = ArrayList<SManga>(items.length())
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            list.add(toModelManga(item))
        }
        recordCursor(root.optJSONObject("metadata")?.optString("nextCursor").orEmpty())
        return MangasPage(list, items.length() >= PAGE_SIZE)
    }

    private fun toModelManga(item: JSONObject): SManga {
        val type = item.optString("type")
        val versions = item.optJSONArray("modelVersions")
        val baseModel = versions?.optJSONObject(0)?.optString("baseModel").orEmpty()
        val creator = item.optJSONObject("creator")?.optString("username").orEmpty()
        return SManga.create().apply {
            url = "$baseUrl/api/v1/models?ids=${item.optInt("id")}"
            title = item.optString("name").ifBlank { "模型 ${item.optInt("id")}" }
            thumbnail_url = modelCover(item)
            author = creator
            artist = baseModel.takeIf { it.isNotBlank() }
            genre = listOfNotNull(
                type.takeIf { it.isNotBlank() },
                baseModel.takeIf { it.isNotBlank() },
                "模型",
            ).joinToString(", ")
            description = modelDescribe(item)
        }
    }

    private fun modelDescribe(item: JSONObject): String = buildString {
        item.optString("type").takeIf { it.isNotBlank() }
            ?.let { append("类型：").append(it).append("\n") }
        item.optJSONObject("creator")?.optString("username")?.takeIf { it.isNotBlank() }
            ?.let { append("作者：").append(it).append("\n") }
        val versions = item.optJSONArray("modelVersions")
        versions?.optJSONObject(0)?.optString("baseModel")?.takeIf { it.isNotBlank() }
            ?.let { append("基础模型：").append(it).append("\n") }
        if (versions != null) append("版本数：").append(versions.length()).append("\n")
        val stats = item.optJSONObject("stats")
        if (stats != null) {
            append("下载 ").append(stats.optInt("downloadCount"))
            append(" · 点赞 ").append(stats.optInt("thumbsUpCount"))
            append(" · 评论 ").append(stats.optInt("commentCount")).append("\n")
        }
        item.optJSONArray("tags")?.let { tags ->
            if (tags.length() > 0) {
                val list = ArrayList<String>()
                for (i in 0 until minOf(tags.length(), 10)) list.add(tags.optString(i))
                append("标签：").append(list.joinToString(" / ")).append("\n")
            }
        }
        append("NSFW：").append(if (item.optBoolean("nsfw")) "是" else "否").append("\n")
        val desc = stripHtml(item.optString("description"))
        if (desc.isNotBlank()) append("\n简介：\n").append(desc.take(500)).append("\n")
        append("\n网页：").append(baseUrl).append("/models/").append(item.optInt("id"))
    }

    private fun modelCover(item: JSONObject): String? {
        val versions = item.optJSONArray("modelVersions") ?: return null
        for (i in 0 until versions.length()) {
            val images = versions.optJSONObject(i)?.optJSONArray("images") ?: continue
            for (j in 0 until images.length()) {
                val img = images.optJSONObject(j) ?: continue
                val u = img.optString("url")
                if (u.isNotBlank() && img.optString("type") == "image") return u
            }
            for (j in 0 until images.length()) {
                val u = images.optJSONObject(j)?.optString("url").orEmpty()
                if (u.isNotBlank()) return u
            }
        }
        return null
    }

    // ============================== 详情 / 章节 ==============================

    override fun mangaDetailsParse(response: Response): SManga {
        val root = JSONObject(response.body.string())
        val item = root.optJSONArray("items")?.optJSONObject(0)
            ?: throw Exception("Civitai：找不到这个作品")
        return if (item.has("modelVersions")) toModelManga(item) else toManga(item)
    }

    override fun chapterListParse(response: Response): List<SChapter> {
        val root = JSONObject(response.body.string())
        val item = root.optJSONArray("items")?.optJSONObject(0)
            ?: throw Exception("Civitai：找不到这个作品")
        return if (item.has("modelVersions")) modelChapters(item) else imageChapters(item)
    }

    private fun imageChapters(item: JSONObject): List<SChapter> {
        val id = item.optInt("id")
        val postId = item.optLong("postId", 0L)
        val chapterUrl = if (postId > 0L) {
            "$baseUrl/api/v1/images?postId=$postId&limit=100&nsfw=X"
        } else {
            "$baseUrl/api/v1/images?imageId=$id&nsfw=X"
        }
        return listOf(
            SChapter.create().apply {
                url = chapterUrl
                name = if (postId > 0L) "图集" else "单图"
                chapter_number = 1f
            },
        )
    }

    private fun modelChapters(model: JSONObject): List<SChapter> = listOf(
        SChapter.create().apply {
            url = "$baseUrl/api/v1/models?ids=${model.optInt("id")}"
            name = "样图"
            chapter_number = 1f
        },
    )

    override fun pageListParse(response: Response): List<Page> {
        val root = JSONObject(response.body.string())
        val items = root.optJSONArray("items") ?: return emptyList()
        val isModel = response.request.url.toString().contains("/api/v1/models")
        val urls = ArrayList<String>()
        if (isModel) {
            val model = items.optJSONObject(0) ?: return emptyList()
            urls.addAll(modelImages(model))
        } else {
            for (i in 0 until items.length()) {
                val u = items.optJSONObject(i)?.optString("url").orEmpty()
                if (u.isNotBlank()) urls.add(u)
            }
        }
        return urls.mapIndexed { index, url -> Page(index, url = url, imageUrl = url) }
    }

    override fun imageUrlParse(response: Response): String = throw UnsupportedOperationException("图片地址已经随页面给出")

    private fun modelImages(model: JSONObject): List<String> {
        val out = ArrayList<String>()
        val versions = model.optJSONArray("modelVersions") ?: return out
        for (i in 0 until versions.length()) {
            val images = versions.optJSONObject(i)?.optJSONArray("images") ?: continue
            for (j in 0 until images.length()) {
                val img = images.optJSONObject(j) ?: continue
                if (img.optString("type") != "image") continue
                val u = img.optString("url")
                if (u.isNotBlank()) out.add(u)
            }
        }
        return out
    }

    // ============================== 工具 ==============================

    private fun itemsOf(root: JSONObject): org.json.JSONArray {
        if (root.has("error")) throw Exception("Civitai：接口报错（${root.optString("error").take(80)}）")
        return root.optJSONArray("items") ?: throw Exception("Civitai：接口返回异常")
    }

    private fun thumbnailOf(item: JSONObject): String? {
        item.optJSONObject("thumbnail")?.optString("url")?.takeIf { it.isNotBlank() }?.let { return it }
        return item.optString("url").takeIf { it.isNotBlank() }
    }

    private fun promptOf(item: JSONObject): String {
        val meta = item.optJSONObject("meta") ?: return ""
        return meta.optString("prompt").trim()
    }

    private fun stripHtml(s: String): String = s
        .replace(Regex("(?i)<br\\s*/?>"), "\n")
        .replace(Regex("(?i)</p>"), "\n")
        .replace(Regex("<[^>]+>"), " ")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace(Regex("[ \\t]+"), " ")
        .replace(Regex("\\n{3,}"), "\n\n")
        .trim()

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private companion object {
        private const val PAGE_SIZE = 20
        private const val MIN_INTERVAL_MS = 900L
    }
}
