package eu.kanade.tachiyomi.animeextension.all.iwara

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import aniyomi.lib.cloudflareinterceptor.CloudflareInterceptor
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
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.security.MessageDigest

@Source
abstract class Iwara : AnimeHttpSource(), ConfigurableAnimeSource {

    // name / lang / baseUrl / versionId are generated from the source { } DSL block
    override val supportsLatest = true

    private val apiUrl = "https://api.iwara.tv"

    private val preferences by getPreferencesLazy()

    // api.iwara.tv sits behind a Cloudflare managed challenge, which answers
    // non-browser TLS fingerprints with the "Just a moment..." page. The
    // interceptor solves it once in a WebView and replays the cookie.
    private val clientWithCloudflare by lazy {
        network.client.newBuilder()
            .addInterceptor(CloudflareInterceptor(network.client))
            .build()
    }

    override val client get() = clientWithCloudflare

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("Referer", "$baseUrl/")
        .set("Origin", baseUrl)
        .set("Accept", "application/json, text/plain, */*")

    // ============================== Catalogue ==============================

    override fun popularAnimeRequest(page: Int): Request =
        GET(listUrl(page, "trending", ""), headers)

    override fun popularAnimeParse(response: Response): AnimesPage = parseList(response)

    override fun latestUpdatesRequest(page: Int): Request =
        GET(listUrl(page, "date", ""), headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseList(response)

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val sortIndex = (filters.find { it is SortFilter } as? SortFilter)?.state ?: 0
        // Text search lives on a different endpoint; "/videos?query=" silently ignores the
        // query and answers with the default catalogue, so it must never be used for search.
        if (query.isNotBlank()) {
            val target = (filters.find { it is TargetFilter } as? TargetFilter)?.state ?: TARGET_AUTO
            if (target == TARGET_AUTHOR) {
                // Only the user index knows uploader names; the video index matches titles and
                // tags, so an author name would always answer with an empty list.
                return GET(userSearchUrl(page, query), headers)
            }
            return GET(
                searchUrl(page, query, SEARCH_SORT_VALUES.getOrNull(sortIndex).orEmpty(), target),
                headers,
            )
        }
        val sort = SORT_VALUES.getOrNull(sortIndex) ?: SORT_VALUES[0]
        return GET(listUrl(page, if (sort == "relevance") "trending" else sort, ""), headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        val url = response.request.url
        val query = url.queryParameter("query").orEmpty()

        if (url.queryParameter("type") == "users") {
            val page = url.queryParameter(MARKER_PAGE)?.toIntOrNull() ?: 1
            val user = pickUser(JSONObject(response.bodyString()), query, allowFallback = true)
            return user?.let { authorVideosPage(it, page) } ?: AnimesPage(emptyList(), false)
        }

        val result = parseList(response)
        val target = url.queryParameter(MARKER_TARGET)?.toIntOrNull() ?: TARGET_AUTO
        if (target == TARGET_VIDEO_ONLY) return result

        // A creator name is usually unique: an exact username match means the query *is* that
        // uploader, so their channel goes on top and the keyword hits follow. Names that only
        // match an uploader's display name are weaker evidence, so those are used only when the
        // keyword index returns nothing at all, which is what an author name normally does.
        val requestedPage = (url.queryParameter("page")?.toIntOrNull() ?: 0) + 1
        val users = client.newCall(GET(userSearchUrl(requestedPage, query), headers)).execute().use { probe ->
            if (!probe.isSuccessful) {
                JSONArray()
            } else {
                JSONObject(probe.bodyString()).optJSONArray("results") ?: JSONArray()
            }
        }
        val byUsername = findUser(users, query, usernameOnly = true)
        if (byUsername != null) {
            val channel = authorVideosPage(byUsername, requestedPage)
            if (channel.animes.isNotEmpty()) {
                val seen = channel.animes.mapTo(HashSet()) { it.url }
                val merged = channel.animes + result.animes.filterNot { it.url in seen }
                return AnimesPage(merged, channel.hasNextPage || result.hasNextPage)
            }
        }
        if (result.animes.isEmpty()) {
            findUser(users, query, usernameOnly = false)
                ?.let { return authorVideosPage(it, requestedPage) }
        }
        return result
    }

    private fun listUrl(page: Int, sort: String, query: String): String {
        val builder = "$apiUrl/videos".toHttpUrl().newBuilder()
            .addQueryParameter("page", (page - 1).coerceAtLeast(0).toString())
            .addQueryParameter("limit", PAGE_SIZE.toString())
            .addQueryParameter("sort", sort)
        if (query.isNotBlank()) {
            builder.addQueryParameter("query", query)
        }
        return builder.build().toString()
    }

    private fun searchUrl(page: Int, query: String, sort: String, target: Int): String {
        val builder = "$apiUrl/search".toHttpUrl().newBuilder()
            .addQueryParameter("query", query)
            .addQueryParameter("type", "videos")
            .addQueryParameter("page", (page - 1).coerceAtLeast(0).toString())
            .addQueryParameter("limit", PAGE_SIZE.toString())
            .addQueryParameter(MARKER_TARGET, target.toString())
        if (sort.isNotBlank()) {
            builder.addQueryParameter("sort", sort)
        }
        return builder.build().toString()
    }

    private fun userSearchUrl(page: Int, query: String): String =
        "$apiUrl/search".toHttpUrl().newBuilder()
            .addQueryParameter("query", query)
            .addQueryParameter("type", "users")
            .addQueryParameter("page", "0")
            .addQueryParameter("limit", USER_LIMIT.toString())
            .addQueryParameter(MARKER_PAGE, page.toString())
            .build()
            .toString()

    /**
     * Picks the uploader the query is about. Exact name/username matches win; with
     * [allowFallback] the first result is used when nothing matches (explicit author search).
     */
    private fun pickUser(root: JSONObject, query: String, allowFallback: Boolean): JSONObject? {
        val users = root.optJSONArray("results") ?: return null
        findUser(users, query, usernameOnly = false)?.let { return it }
        return if (allowFallback) users.optJSONObject(0) else null
    }

    private fun findUser(users: JSONArray, query: String, usernameOnly: Boolean): JSONObject? {
        for (i in 0 until users.length()) {
            val user = users.optJSONObject(i) ?: continue
            if (user.optString("username").equals(query, true)) return user
            if (!usernameOnly && user.optString("name").equals(query, true)) return user
        }
        return null
    }

    /** Pages one uploader's videos; the API filters by user id, not by username. */
    private fun authorVideosPage(user: JSONObject, page: Int): AnimesPage {
        val userId = user.optString("id")
        if (userId.isBlank()) return AnimesPage(emptyList(), false)
        val url = "$apiUrl/videos".toHttpUrl().newBuilder()
            .addQueryParameter("user", userId)
            .addQueryParameter("page", (page - 1).coerceAtLeast(0).toString())
            .addQueryParameter("limit", PAGE_SIZE.toString())
            .addQueryParameter("sort", "date")
            .build()
        val fetched = client.newCall(GET(url.toString(), headers)).execute()
        if (!fetched.isSuccessful) {
            fetched.close()
            return AnimesPage(emptyList(), false)
        }
        val results = JSONObject(fetched.use { it.bodyString() })
            .optJSONArray("results") ?: JSONArray()
        val animes = ArrayList<SAnime>(results.length())
        for (i in 0 until results.length()) {
            results.optJSONObject(i)?.let { animes.add(it.toSAnime()) }
        }
        return AnimesPage(animes, results.length() >= PAGE_SIZE)
    }

    private fun parseList(response: Response): AnimesPage {
        val root = JSONObject(response.bodyString())
        val results = root.optJSONArray("results") ?: JSONArray()
        val animes = ArrayList<SAnime>(results.length())
        for (i in 0 until results.length()) {
            results.optJSONObject(i)?.let { animes.add(it.toSAnime()) }
        }
        return AnimesPage(animes, results.length() >= PAGE_SIZE)
    }

    private fun JSONObject.toSAnime(): SAnime = SAnime.create().apply {
        url = "/video/${optString("id")}"
        title = optStringOrNull("title") ?: "Iwara video"
        thumbnail_url = thumbnailUrl()
        description = optStringOrNull("body")
        genre = tagList()
        author = optJSONObject("user")?.optString("name")?.ifBlank { null }
        status = SAnime.COMPLETED
    }

    // ============================== Details ==============================

    override fun animeDetailsRequest(anime: SAnime): Request =
        GET("$apiUrl/video/${anime.url.substringAfterLast('/')}", headers)

    override fun animeDetailsParse(response: Response): SAnime {
        val data = JSONObject(response.bodyString())
        return SAnime.create().apply {
            url = "/video/${data.optString("id")}"
            title = data.optStringOrNull("title") ?: "Iwara video"
            description = data.optStringOrNull("body")
            genre = data.tagList()
            author = data.optJSONObject("user")?.optString("name")?.ifBlank { null }
            thumbnail_url = data.thumbnailUrl()
            status = SAnime.COMPLETED
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request = animeDetailsRequest(anime)

    override fun episodeListParse(response: Response): List<SEpisode> {
        val id = response.request.url.pathSegments.lastOrNull() ?: return emptyList()
        return listOf(
            SEpisode.create().apply {
                url = "/video/$id"
                name = "Video"
                episode_number = 1f
                date_upload = System.currentTimeMillis()
            },
        )
    }

    override fun seasonListRequest(anime: SAnime): Request =
        throw UnsupportedOperationException("Iwara has no seasons")

    override fun seasonListParse(response: Response): List<SAnime> = emptyList()

    // ============================== Videos ==============================

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> = listOf(
        Hoster(
            hosterUrl = episode.url.substringAfterLast('/'),
            hosterName = "Iwara",
        ),
    )

    // Unused: getHosterList / getVideoList are fully overridden for the API flow.
    override fun hosterListParse(response: Response): List<Hoster> =
        throw UnsupportedOperationException("Iwara uses a direct API flow")

    override fun videoListParse(response: Response, hoster: Hoster): List<Video> =
        throw UnsupportedOperationException("Iwara uses a direct API flow")

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val videoId = hoster.hosterUrl.substringAfterLast('/')
        val detail = JSONObject(
            client.newCall(GET("$apiUrl/video/$videoId", headers)).awaitSuccess().bodyString(),
        )

        val fileUrl = detail.optStringOrNull("fileUrl")
        if (fileUrl.isNullOrBlank()) {
            throw Exception("Iwara: 视频不可用（可能已删除、私密，或需要登录）")
        }

        val url = fileUrl.toHttpUrl()
        val expires = url.queryParameter("expires").orEmpty()
        val lastSegment = url.pathSegments.lastOrNull().orEmpty()
        val fileHeaders = headers.newBuilder()
            .set("X-Version", sha1("${lastSegment}_${expires}_$X_VERSION_SALT"))
            .build()

        val files = JSONArray(
            client.newCall(GET(fileUrl, fileHeaders)).awaitSuccess().bodyString(),
        )

        val sourceHeight = detail.optJSONObject("file")?.optInt("height") ?: 0
        val sourceWidth = detail.optJSONObject("file")?.optInt("width") ?: 0

        val videos = ArrayList<Video>(files.length())
        for (i in 0 until files.length()) {
            val file = files.optJSONObject(i) ?: continue
            val view = file.optJSONObject("src")?.optString("view").orEmpty()
            if (view.isBlank()) continue

            val label = file.optString("name", "video")
            val resolution = when {
                label.equals("Source", true) -> sourceHeight
                label.toIntOrNull() != null -> label.toInt()
                else -> 0
            }
            val title = when {
                label.equals("Source", true) && sourceHeight > 0 -> "Source (${sourceHeight}p)"
                label.equals("Source", true) -> "Source"
                label.equals("preview", true) -> "preview"
                resolution > 0 -> "${resolution}p"
                else -> label
            }

            videos.add(
                Video(
                    videoUrl = if (view.startsWith("//")) "https:$view" else view,
                    videoTitle = title,
                    resolution = resolution,
                    headers = videoHeaders,
                ),
            )
        }

        return videos.sortedForUser()
    }

    private val videoHeaders: Headers by lazy {
        Headers.Builder()
            .set("Referer", "$baseUrl/")
            .build()
    }

    private fun List<Video>.sortedForUser(): List<Video> {
        val showPreview = preferences.getBoolean("show_preview", false)
        val visible = if (showPreview) this else filterNot { it.videoTitle == "preview" }
        val preferred = preferences.getString("preferred_quality", "") ?: ""
        return visible.sortedByDescending { it.resolution }
            .sortedByDescending { it.videoTitle.startsWith(preferred) && preferred.isNotBlank() }
    }

    // ============================== Filters ==============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("搜索结果会用这里的排序；按名称搜索时 relevance 才有效"),
        SortFilter("Sort", SORT_LABELS),
        AnimeFilter.Header("搜作者：输入作者名/用户名，直接列出该作者的投稿"),
        TargetFilter("搜索目标", TARGET_LABELS),
    )

    internal class SortFilter(name: String, labels: Array<String>) :
        AnimeFilter.Select<String>(name, labels)

    internal class TargetFilter(name: String, labels: Array<String>) :
        AnimeFilter.Select<String>(name, labels)

    // ============================== Preferences ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = "show_preview"
            title = "显示 preview 低清预览流"
            summary = "关闭后只保留原画、540p、360p"
            setDefaultValue(false)
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = "preferred_quality"
            title = "优先画质"
            entries = arrayOf("不指定", "Source", "540p", "360p", "preview")
            entryValues = arrayOf("", "Source", "540p", "360p", "preview")
            setDefaultValue("")
            summary = "%s"
        }.also(screen::addPreference)
    }

    // ============================== Helpers ==============================

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (!has(key) || isNull(key)) null else optString(key).ifBlank { null }

    /**
     * `thumbnail-00.jpg` is a 220x160 crop, which looks blurry on a phone. The image service
     * also exposes the full-size frame (or the uploader's custom cover) under `/image/original/`.
     */
    private fun JSONObject.thumbnailUrl(): String? {
        val custom = optJSONObject("customThumbnail")?.optString("id").orEmpty()
        val id = custom.ifBlank { optJSONObject("file")?.optString("id").orEmpty() }
        return if (id.isBlank()) {
            null
        } else {
            "https://files.iwara.tv/image/original/$id/thumbnail-00.jpg"
        }
    }

    private fun JSONObject.tagList(): String? {
        val tags = optJSONArray("tags") ?: return null
        val names = ArrayList<String>(tags.length())
        for (i in 0 until tags.length()) {
            val tag = tags.opt(i)
            val name = when (tag) {
                is JSONObject -> tag.optString("id")
                is String -> tag
                else -> JSONTokener(tag.toString()).nextValue() as? String ?: ""
            }
            if (name.isNotBlank()) names.add(name)
        }
        return names.takeIf { it.isNotEmpty() }?.joinToString()
    }

    private fun sha1(input: String): String = MessageDigest.getInstance("SHA-1")
        .digest(input.toByteArray())
        .joinToString("") { "%02x".format(it) }

    companion object {
        private const val PAGE_SIZE = 32
        private const val USER_LIMIT = 10
        private const val X_VERSION_SALT = "mSvL05GfEmeEmsEYfGCnVpEjYgTJraJN"

        // Markers carried on our own requests so the parse step knows which index answered.
        private const val MARKER_TARGET = "__target"
        private const val MARKER_PAGE = "__page"
        private const val TARGET_AUTO = 0
        private const val TARGET_VIDEO_ONLY = 1
        private const val TARGET_AUTHOR = 2
        private val TARGET_LABELS = arrayOf(
            "自动（视频为空时按作者）",
            "只搜视频",
            "只搜作者",
        )

        private val SORT_VALUES = arrayOf("relevance", "trending", "date", "popularity", "views", "likes")

        // "/search" accepts a smaller set of sort keys than "/videos" (unknown keys 500/empty).
        private val SEARCH_SORT_VALUES = arrayOf("", "date", "date", "views", "views", "likes")
        private val SORT_LABELS = arrayOf(
            "Relevance (搜索)",
            "Trending",
            "Latest",
            "Popularity",
            "Most viewed",
            "Most liked",
        )
    }
}
