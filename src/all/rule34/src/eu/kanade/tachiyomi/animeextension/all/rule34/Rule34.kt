package eu.kanade.tachiyomi.animeextension.all.rule34

import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimeUpdateStrategy
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addEditTextPreference
import keiyoushi.utils.delegate
import keiyoushi.utils.getPreferencesLazy
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Rule34 (rule34.xxx) 只读浏览源。
 *
 * - 数据来自站点公开 API：`https://api.rule34.xxx/index.php?page=dapi&s=post&q=index&json=1`。
 *   该接口现要求 API 凭证（`user_id` + `api_key`，在 rule34.xxx 登录后的 Options → API Keys 获取），
 *   未填写时列表会直接提示去设置里填写。
 * - 一个帖子 = 一个条目；原文件（图片 / GIF / 视频）作为剧集，图片帖另附「预览样图」。
 * - 直连处理：
 *   1. 系统 DNS 对 `*.rule34.xxx` 有污染，插件 OkHttp 走 [Rule34Dns] 固定解析到 Cloudflare 边缘；
 *   2. `wimg.rule34.xxx` 会弹 Cloudflare 人机挑战，全部改写成同路径的 `api-cdn.rule34.xxx`（实测无挑战）；
 *   3. 缩略图（Coil）与播放地址（mpv）不走插件 OkHttp，统一包装成回环地址由 [Rule34LocalProxy] 回源。
 */
@Source
class Rule34(
    override val lang: String,
    override val id: Long,
) : AniSource(), ConfigurableAnimeSource {

    override val name = "Rule34"
    override val baseUrl = "https://rule34.xxx"
    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private val userIdPref by preferences.delegate(PREF_USER_ID, "")
    private val apiKeyPref by preferences.delegate(PREF_API_KEY, "")
    private val blockedTagsPref by preferences.delegate(PREF_BLOCKED_TAGS, DEFAULT_BLOCKED_TAGS)

    // ============================== 设置 ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addPreference(
            Preference(screen.context).apply {
                title = "如何获取 API 凭证"
                summary = "在浏览器登录 rule34.xxx → 右上角 Options → API Keys，" +
                    "复制 user_id 和 api_key 填到下面两项。接口没有凭证会返回 Missing authentication。"
            },
        )
        screen.addEditTextPreference(
            key = PREF_USER_ID,
            default = "",
            title = "user_id",
            summary = "账号 ID（纯数字），来自 rule34.xxx 的 Options → API Keys",
            dialogMessage = "例如 1234567，只要数字部分",
            validate = { it.isBlank() || it.trim().all(Char::isDigit) },
            validationMessage = { "user_id 应为纯数字" },
        )
        screen.addEditTextPreference(
            key = PREF_API_KEY,
            default = "",
            title = "api_key",
            summary = "API 密钥，来自 rule34.xxx 的 Options → API Keys",
            dialogMessage = "整段复制 api_key（大小写敏感，不要带空格）",
        )
        screen.addPreference(
            Preference(screen.context).apply {
                title = "屏蔽标签说明"
                summary = "列表、热门、搜索都会自动排除下面填的标签（接口 -标签 + 本地再过滤一次）。" +
                    "用空格或逗号分隔，填纯标签名即可（例如 loli），不要带 - 前缀；留空 = 不屏蔽。"
            },
        )
        screen.addEditTextPreference(
            key = PREF_BLOCKED_TAGS,
            default = DEFAULT_BLOCKED_TAGS,
            title = "屏蔽标签（黑名单）",
            summary = "常见屏蔽词（默认已填）",
            getSummary = { raw ->
                val list = parseBlockedTags(raw)
                if (list.isEmpty()) {
                    "未设置（留空 = 不屏蔽）"
                } else {
                    val preview = list.take(8).joinToString(" ")
                    "已启用 ${list.size} 个：$preview${if (list.size > 8) " …" else ""}"
                }
            },
            dialogMessage = "空格或逗号分隔；填标签名，不要带 - 前缀；留空表示不屏蔽。\n" +
                "默认：$DEFAULT_BLOCKED_TAGS",
        )
    }

    // ============================== 列表 ==============================

    override suspend fun getPopularAnime(page: Int): AnimesPage =
        fetchList(page, "sort:score")

    override suspend fun getLatestUpdates(page: Int): AnimesPage =
        fetchList(page, "")

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val tags = ArrayList<String>()
        val raw = query.trim()
        if (raw.isNotEmpty()) tags.add(raw)
        SORT_VALUES.getOrNull(sortOf(filters))?.takeIf { it.isNotEmpty() }?.let(tags::add)
        RATING_VALUES.getOrNull(ratingOf(filters))?.takeIf { it.isNotEmpty() }?.let(tags::add)
        return fetchList(page, tags.joinToString(" "))
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header(
            "搜索框直接填站点标签：多个标签用空格分隔（同时满足），-标签 表示排除，例如：cat_ears 1girl -comic。",
        ),
        AnimeFilter.Header(
            "需要在插件设置里填写 rule34.xxx 的 user_id 和 api_key（Options → API Keys），否则接口返回 Missing authentication。",
        ),
        AnimeFilter.Header(
            "列表 / 热门 / 搜索都会自动排除插件设置里的「屏蔽标签（黑名单）」，默认已填一批常见屏蔽词，可在设置里增删或清空。",
        ),
        SortFilter(),
        RatingFilter(),
    )

    private suspend fun fetchList(page: Int, tags: String): AnimesPage {
        val blocked = blockedTags()
        val excluded = blocked.joinToString(" ") { "-$it" }
        val queryTags = listOf(tags, excluded).filter { it.isNotBlank() }.joinToString(" ")
        val raw = fetchPosts(page, queryTags)
        // 站点对个别 -标签 会放行（实测 -bestiality 仍返回带该标签的帖子），本地再按标签精确过滤一次兜底。
        val posts = if (blocked.isEmpty()) {
            raw
        } else {
            val blockedSet = blocked.toHashSet()
            raw.filter { post -> post.tags.none { it.lowercase(Locale.US) in blockedSet } }
        }
        return AnimesPage(posts.map { it.toSAnime() }, raw.size >= PAGE_SIZE)
    }

    private fun blockedTags(): List<String> = parseBlockedTags(blockedTagsPref)

    private fun parseBlockedTags(raw: String): List<String> =
        raw.split(Regex("""[\s,，;；]+"""))
            .map { it.trim().trimStart('-').lowercase(Locale.US) }
            .filter { it.isNotEmpty() }
            .distinct()

    // ============================== 详情 / 剧集 ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val id = postId(anime.url)
            ?: throw Exception("Rule34：无法识别帖子编号，请刷新列表后重试。")
        val post = fetchPost(id)
        val newAnime = if (fetchDetails) post.toSAnime() else anime
        val newEpisodes = if (fetchEpisodes) listOf(episodeFor(post)) else episodes
        return SAnimeUpdate(newAnime, newEpisodes)
    }

    private fun episodeFor(post: R34Post): SEpisode = SEpisode.create().apply {
        url = postPath(post.id)
        name = when {
            post.isVideo -> "原文件 · 视频"
            post.isGif -> "原文件 · GIF"
            else -> "原文件 · 图片"
        }
        episode_number = 1f
        scanlator = NAME
    }

    // ============================== 播放 ==============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val id = postId(episode.url) ?: return emptyList()
        return listOf(Hoster(hosterUrl = id.toString(), hosterName = NAME))
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val id = hoster.hosterUrl.toLongOrNull() ?: postId(hoster.hosterUrl) ?: return emptyList()
        val post = fetchPost(id)
        val videos = ArrayList<Video>()

        val file = cdnUrl(post.fileUrl)
        if (file.isNotEmpty()) {
            videos.add(
                Video(
                    videoUrl = Rule34LocalProxy.wrap(file),
                    videoTitle = when {
                        post.isVideo -> "原视频"
                        post.isGif -> "原图 GIF"
                        else -> "原图"
                    },
                    headers = mediaHeaders(),
                    preferred = true,
                ),
            )
        }

        val sample = cdnUrl(post.sampleUrl)
        if (!post.isVideo && sample.isNotEmpty() && sample != file) {
            videos.add(
                Video(
                    videoUrl = Rule34LocalProxy.wrap(sample),
                    videoTitle = "预览样图",
                    headers = mediaHeaders(),
                ),
            )
        }

        if (videos.isEmpty()) throw Exception("Rule34：这个帖子没有可用的媒体地址。")
        return videos
    }

    // ============================== 网络 ==============================

    /** 直连：rule34.xxx 全域固定解析到 Cloudflare 边缘（本地媒体中转另有自己的 upstream，也带 [Rule34Dns]）。 */
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = dns(Rule34Dns)

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", USER_AGENT)
        .set("Referer", "$baseUrl/")
        .set("Accept", "application/json, text/plain, */*")
        .set("Accept-Language", "en-US,en;q=0.9")

    private val apiHeaders: Headers by lazy {
        headers.newBuilder()
            .set("Accept", "application/json, text/plain, */*")
            .build()
    }

    private fun mediaHeaders(): Headers = headers.newBuilder()
        .set("Accept", "*/*")
        .build()

    private fun userId(): String = userIdPref.trim()

    private fun apiKey(): String = apiKeyPref.trim()

    private fun requireCredentials() {
        if (userId().isEmpty() || apiKey().isEmpty()) {
            throw Exception(
                "Rule34：还没填写 API 凭证。请到 设置 → 扩展设置 → Rule34 填写 user_id 和 api_key" +
                    "（在浏览器登录 rule34.xxx → Options → API Keys 获取）。",
            )
        }
    }

    private suspend fun fetchPosts(page: Int, tags: String): List<R34Post> {
        val builder = apiUrl().newBuilder()
            .addQueryParameter("page", "dapi")
            .addQueryParameter("s", "post")
            .addQueryParameter("q", "index")
            .addQueryParameter("json", "1")
            .addQueryParameter("limit", PAGE_SIZE.toString())
            .addQueryParameter("pid", (page - 1).toString())
        if (tags.isNotBlank()) builder.addQueryParameter("tags", tags)
        return parsePosts(requestApi(builder.build()))
    }

    private suspend fun fetchPost(id: Long): R34Post {
        val url = apiUrl().newBuilder()
            .addQueryParameter("page", "dapi")
            .addQueryParameter("s", "post")
            .addQueryParameter("q", "index")
            .addQueryParameter("json", "1")
            .addQueryParameter("id", id.toString())
            .build()
        return parsePosts(requestApi(url)).firstOrNull()
            ?: throw Exception("Rule34：帖子 #$id 不存在、已删除，或当前 API 凭证无权查看。")
    }

    private fun apiUrl(): HttpUrl = API_URL.toHttpUrl()

    private suspend fun requestApi(url: HttpUrl): String {
        requireCredentials()
        val withAuth = url.newBuilder()
            .addQueryParameter("user_id", userId())
            .addQueryParameter("api_key", apiKey())
            .build()
        val response = client.get(
            withAuth,
            apiHeaders,
            cacheControl = CacheControl.FORCE_NETWORK,
            ensureSuccess = false,
        )
        return response.use { res ->
            val code = res.code
            val body = res.body.string()
            if (code == 403 || code == 503) throw Exception(CLOUDFLARE_MESSAGE)
            if (!res.isSuccessful) throw Exception("Rule34：接口请求失败（HTTP $code）")
            checkApiBody(body)
            body
        }
    }

    /** 接口成功时返回 JSON 数组；出错时会返回 JSON 字符串（错误说明）或 HTML。 */
    private fun checkApiBody(body: String) {
        val head = body.trimStart()
        if (head.isEmpty()) return
        if (head.startsWith("<")) throw Exception(CLOUDFLARE_MESSAGE)
        if (head.startsWith("\"")) {
            val msg = runCatching { JSONTokener(head).nextValue() as? String }.getOrNull().orEmpty()
            throw Exception(apiErrorMessage(msg))
        }
        if (head.startsWith("{")) {
            val obj = runCatching { JSONObject(head) }.getOrNull()
            val msg = obj?.str("error").orEmpty()
                .ifBlank { obj?.str("message").orEmpty() }
            if (msg.isNotBlank()) throw Exception(apiErrorMessage(msg))
            throw Exception("Rule34：接口返回了异常数据（${head.take(100)}）")
        }
    }

    private fun parsePosts(body: String): List<R34Post> {
        val head = body.trimStart()
        if (head.isEmpty()) return emptyList()
        checkApiBody(head)
        if (!head.startsWith("[")) return emptyList()
        val array = runCatching { JSONArray(head) }.getOrNull()
            ?: throw Exception("Rule34：接口返回的 JSON 无法解析。")
        val posts = ArrayList<R34Post>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            R34Post.from(obj)?.let(posts::add)
        }
        return posts
    }

    private fun apiErrorMessage(msg: String): String {
        val text = msg.trim()
        return when {
            text.contains("missing authentication", ignoreCase = true) ->
                "Rule34：接口提示缺少认证（Missing authentication）。请到插件设置填写 user_id 和 api_key" +
                    "（rule34.xxx 登录后 → Options → API Keys）。"
            text.contains("auth", ignoreCase = true) ||
                text.contains("api_key", ignoreCase = true) ||
                text.contains("api key", ignoreCase = true) ||
                text.contains("user_id", ignoreCase = true) ||
                text.contains("user id", ignoreCase = true) ->
                "Rule34：API 凭证无效（$text）。请到插件设置里检查 user_id 和 api_key。"
            text.isBlank() -> "Rule34：接口返回了错误，但没有给出原因。"
            else -> "Rule34：$text"
        }
    }

    // ============================== 解析工具 ==============================

    private fun R34Post.toSAnime(): SAnime {
        val tagPreview = tags.take(2).joinToString(" ")
        val title = buildString {
            append('#').append(id)
            if (tagPreview.isNotEmpty()) append(" · ").append(tagPreview)
        }.take(90)
        return SAnime.create().apply {
            url = postPath(id)
            this.title = title
            author = owner.takeIf { it.isNotBlank() }
            genre = tags.take(6).joinToString(", ").takeIf { it.isNotBlank() }
            thumbnail_url = thumbSource()?.let { Rule34LocalProxy.wrap(cdnUrl(it)) }
            description = buildDescription()
            status = SAnime.COMPLETED
            update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
            initialized = false
        }
    }

    private fun R34Post.thumbSource(): String? =
        previewUrl.takeIf { it.isNotBlank() }
            ?: sampleUrl.takeIf { it.isNotBlank() }
            ?: fileUrl.takeIf { it.isNotBlank() && !isVideo }

    private fun R34Post.buildDescription(): String = buildString {
        append("评分 ").append(score)
        if (rating.isNotBlank()) append(" · 分级 ").append(rating)
        if (width > 0 && height > 0) append(" · ").append(width).append('×').append(height)
        if (owner.isNotBlank()) append(" · 上传者 ").append(owner)
        formatDate(createdAt)?.let { append(" · ").append(it) }
        if (tags.isNotEmpty()) append("\n\n标签：").append(tags.joinToString(" "))
        if (source.isNotBlank() && source.startsWith("http")) append("\n\n来源：").append(source)
        append("\n\n原帖：").append(baseUrl).append(postPath(id))
        append("\n（剧集里的“原文件”是站点原始图片 / GIF / 视频；图片帖另有“预览样图”可快速查看。）")
    }.take(DESCRIPTION_LIMIT)

    private fun formatDate(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        val parsed = runCatching {
            SimpleDateFormat("EEE MMM dd HH:mm:ss Z yyyy", Locale.US).parse(value)
        }.getOrNull() ?: return value.take(32)
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(parsed.time))
    }

    /** 媒体地址统一成同路径的 `api-cdn.rule34.xxx`（api-cdn 直接提供原图 / 缩略图 / 样图；回环中转会按 SNI 策略回源）。 */
    private fun cdnUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val absolute = when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("http://", ignoreCase = true) -> "https://" + trimmed.substring(7)
            else -> trimmed
        }
        val url = absolute.toHttpUrlOrNull() ?: return absolute
        val host = url.host.lowercase(Locale.US)
        if (host != "wimg.rule34.xxx" && host != "api-cdn.rule34.xxx" && host != "www.rule34.xxx") {
            return absolute
        }
        return url.newBuilder()
            .scheme("https")
            .host("api-cdn.rule34.xxx")
            .build()
            .toString()
    }

    private fun postPath(id: Long): String = "/index.php?page=post&s=view&id=$id"

    private fun postId(url: String): Long? =
        POST_ID_REGEX.find(url)?.groupValues?.get(1)?.toLongOrNull()
            ?: TRAILING_ID_REGEX.find(url)?.groupValues?.get(1)?.toLongOrNull()

    private fun sortOf(filters: AnimeFilterList): Int =
        filters.filterIsInstance<SortFilter>().firstOrNull()?.state ?: 0

    private fun ratingOf(filters: AnimeFilterList): Int =
        filters.filterIsInstance<RatingFilter>().firstOrNull()?.state ?: 0

    private data class R34Post(
        val id: Long,
        val createdAt: String,
        val score: Int,
        val width: Int,
        val height: Int,
        val fileUrl: String,
        val sampleUrl: String,
        val previewUrl: String,
        val rating: String,
        val tags: List<String>,
        val owner: String,
        val source: String,
    ) {
        val isVideo: Boolean get() = VIDEO_EXT_REGEX.containsMatchIn(fileUrl)
        val isGif: Boolean get() = GIF_EXT_REGEX.containsMatchIn(fileUrl)

        companion object {
            fun from(o: JSONObject): R34Post? {
                val id = o.optString("id", "").trim().toLongOrNull()
                    ?: o.optLong("id", 0L).takeIf { it > 0 }
                    ?: return null
                val rawTags = (o.opt("tags") as? String).orEmpty()
                return R34Post(
                    id = id,
                    createdAt = o.str("created_at"),
                    score = o.int("score"),
                    width = o.int("width"),
                    height = o.int("height"),
                    fileUrl = o.str("file_url"),
                    sampleUrl = o.str("sample_url"),
                    previewUrl = o.str("preview_url"),
                    rating = o.str("rating"),
                    tags = rawTags.split(Regex("""\s+""")).filter { it.isNotBlank() },
                    owner = o.str("owner"),
                    source = o.str("source"),
                )
            }
        }
    }

    private class SortFilter : AnimeFilter.Select<String>(
        "排序",
        arrayOf("默认（最新）", "评分最高"),
    )

    private class RatingFilter : AnimeFilter.Select<String>(
        "分级",
        arrayOf("全部", "仅 explicit", "仅 questionable", "仅 safe"),
    )

    companion object {
        private const val NAME = "Rule34"
        private const val API_URL = "https://api.rule34.xxx/index.php"
        private const val PREF_USER_ID = "user_id"
        private const val PREF_API_KEY = "api_key"
        private const val PREF_BLOCKED_TAGS = "blocked_tags"

        /** 默认屏蔽：幼态 / 未成年相关、极端血腥或猎奇类。用户可在设置里自行增删，留空即关闭。 */
        private const val DEFAULT_BLOCKED_TAGS =
            "loli shota lolicon shotacon child underage toddler infant preteen " +
                "guro gore scat vore snuff necrophilia bestiality zoophilia watersports vomit amputation"
        private const val PAGE_SIZE = 50
        private const val DESCRIPTION_LIMIT = 6000
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val CLOUDFLARE_MESSAGE =
            "Rule34：被 Cloudflare 拦住或页面异常（HTTP 403/503）。请稍后再试，或检查当前的直连网络是否可用。"

        private val SORT_VALUES = arrayOf("", "sort:score")
        private val RATING_VALUES = arrayOf("", "rating:explicit", "rating:questionable", "rating:safe")
        private val POST_ID_REGEX = Regex("""[?&]id=(\d+)""")
        private val TRAILING_ID_REGEX = Regex("""(?:^|/)(\d+)/?$""")
    }
}

private fun JSONObject.str(key: String): String =
    if (isNull(key)) "" else optString(key, "").trim()

private fun JSONObject.int(key: String): Int =
    optString(key, "").trim().toIntOrNull() ?: optInt(key, 0)

private val VIDEO_EXT_REGEX = Regex("""\.(?:mp4|webm|mov|m4v)(?:[?#].*)?$""", RegexOption.IGNORE_CASE)

private val GIF_EXT_REGEX = Regex("""\.gif(?:[?#].*)?$""", RegexOption.IGNORE_CASE)
