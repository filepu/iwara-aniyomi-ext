package eu.kanade.tachiyomi.animeextension.all.iwara

import android.text.InputType
import androidx.preference.EditTextPreference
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
import keiyoushi.utils.addEditTextPreference
import keiyoushi.utils.bodyString
import keiyoushi.utils.getPreferencesLazy
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

@Source
abstract class Iwara : AnimeHttpSource(), ConfigurableAnimeSource {

    // name / lang / baseUrl / versionId are generated from the source { } DSL block
    override val supportsLatest = true

    private val apiUrl = "https://api.iwara.tv"

    private val preferences by getPreferencesLazy()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val authLock = Any()
    private var authKey: String? = null
    private var authRefreshToken: String? = null
    private var authAccessToken: String? = null
    private var authAccessTokenExpiresAt = 0L

    // The user index is queried on every search page; the answer only changes when the query does.
    private val userSearchCache = ConcurrentHashMap<String, String>()

    // Exact tag names rarely appear or disappear, so remember the lookup for the session.
    private val tagLookupCache = ConcurrentHashMap<String, Boolean>()

    private val searchMergeLock = Any()
    private var searchMergeGeneration = 0L
    private var searchMergeState: MergedSearchState? = null

    // api.iwara.tv sits behind a Cloudflare managed challenge, which answers
    // non-browser TLS fingerprints with the "Just a moment..." page. The
    // interceptor solves it once in a WebView and replays the cookie.
    // 直连：系统 DNS 被污染，改用内置 Cloudflare 边缘 IP；配合 Chrome UA 绕开 WAF 的 UA 拦截。
    private val clientWithCloudflare by lazy {
        network.client.newBuilder()
            .dns(IwaraDns)
            .addInterceptor(CloudflareInterceptor(network.client))
            .build()
    }

    override val client get() = clientWithCloudflare

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", CHROME_UA)
        .set("Accept-Language", "zh-CN,zh;q=0.9")
        .set("Referer", "$baseUrl/")
        .set("Origin", baseUrl)
        .set("X-Site", "www.iwara.tv")
        .set("Accept", "application/json, text/plain, */*")

    // ============================== Catalogue ==============================

    override fun popularAnimeRequest(page: Int): Request =
        GET(listUrl(page, "trending", ""), apiHeaders())

    override fun popularAnimeParse(response: Response): AnimesPage =
        applyListFilters(parseList(response))

    // Logged-in users get followed uploaders here; without login, keep the public latest feed.
    override fun latestUpdatesRequest(page: Int): Request =
        if (hasCredentials()) subscribedVideosRequest(page) else GET(listUrl(page, "date", ""), apiHeaders())

    override fun latestUpdatesParse(response: Response): AnimesPage {
        if (response.request.url.queryParameter("subscribed") != "true") {
            return applyListFilters(parseList(response))
        }
        if (response.isSuccessful) return applyListFilters(parseList(response))

        val errorBody = response.bodyString()
        val authRejected = response.code == 401 ||
            (response.code == 403 && errorBody.trimStart().startsWith("{"))
        if (!authRejected) {
            throw Exception("Iwara 订阅更新加载失败（HTTP ${response.code}）：${apiErrorMessage(errorBody, response.code)}")
        }

        // 访问令牌可能过期；刷新后重试一次，和网页端一致。
        invalidateAccessToken()
        val page = (response.request.url.queryParameter("page")?.toIntOrNull() ?: 0) + 1
        val retry = subscribedVideosRequest(page)
        client.newCall(retry).execute().use { retryResponse ->
            if (retryResponse.isSuccessful) return applyListFilters(parseList(retryResponse))
            throw Exception(
                "Iwara 订阅更新加载失败（HTTP ${retryResponse.code}）：" +
                    apiErrorMessage(retryResponse.bodyString(), retryResponse.code),
            )
        }
    }

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val sortIndex = (filters.find { it is SortFilter } as? SortFilter)?.state ?: 0
        val tag = normalizeTag((filters.find { it is TagFilter } as? TagFilter)?.state.orEmpty())
        if (tag.isNotEmpty()) {
            // Exact tag listing: the website uses /videos?tags=<id>, not the keyword index.
            return GET(tagListUrl(page, tagSort(sortIndex), tag), apiHeaders())
        }
        // Text search lives on a different endpoint; "/videos?query=" silently ignores the
        // query and answers with the default catalogue, so it must never be used for search.
        if (query.isNotBlank()) {
            val target = (filters.find { it is TargetFilter } as? TargetFilter)?.state ?: TARGET_AUTO
            if (target == TARGET_AUTHOR) {
                // Only the user index knows uploader names; the video index matches titles and
                // tags, so an author name would always answer with an empty list.
                return GET(userSearchUrl(page, query), apiHeaders())
            }
            // Spaces split the query into independent searches. Merge their keyword indexes
            // (plus each term's exact tag listing when it is a tag) instead of asking Iwara
            // for a single phrase, which only returns videos containing every word.
            val terms = splitSearchTerms(query)
            if (terms.size > 1) {
                return mergedSearchRequest(page, query, terms, sortIndex, target)
            }
            // A tag typed into the search box should return the union of the keyword index and
            // the exact tag listing; neither one covers all matching videos on its own.
            val queryTag = normalizeTag(query)
            if (tagExists(queryTag)) {
                return mergedSearchRequest(page, query, terms, sortIndex, target)
            }
            return GET(
                searchUrl(page, query, SEARCH_SORT_VALUES.getOrNull(sortIndex).orEmpty(), target),
                apiHeaders(),
            )
        }
        val sort = SORT_VALUES.getOrNull(sortIndex) ?: SORT_VALUES[0]
        return GET(listUrl(page, if (sort == "relevance") "trending" else sort, ""), apiHeaders())
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        val url = response.request.url
        val query = url.queryParameter("query").orEmpty()

        if (url.queryParameter("type") == "users") {
            // Explicit author search: the user index is the entry point, then its channel.
            val page = url.queryParameter(MARKER_PAGE)?.toIntOrNull() ?: 1
            val users = JSONObject(response.bodyString()).optJSONArray("results") ?: JSONArray()
            return firstAuthorPage(users, query, page)
        }

        if (url.queryParameter(MARKER_MERGED) == "1") {
            return parseMergedSearch(response)
        }

        val result = parseList(response)
        // Exact tag listings come from /videos?tags=; never mix in the author index.
        if (url.queryParameter("tags") != null) return result
        val target = url.queryParameter(MARKER_TARGET)?.toIntOrNull() ?: TARGET_AUTO
        if (target == TARGET_VIDEO_ONLY) return result

        val requestedPage = (url.queryParameter("page")?.toIntOrNull() ?: 0) + 1
        val users = fetchUsers(query)
        if (users.length() == 0) return result

        // An exact username match means the query *is* that uploader, so the channel is listed
        // on top and the keyword hits follow. Display names are not unique on Iwara, so a name
        // match is only trusted when exactly one of the accounts actually has uploads.
        val userId = findUser(users, query, usernameOnly = true)?.optString("id")
            ?.ifBlank { null }
            ?: uniqueUploaderId(users, query)
        if (userId == null) return result

        val channel = authorVideosPage(userId, requestedPage)
        if (channel.animes.isEmpty()) return result
        val seen = channel.animes.mapTo(HashSet()) { it.url }
        val merged = channel.animes + result.animes.filterNot { it.url in seen }
        return AnimesPage(merged, channel.hasNextPage || result.hasNextPage)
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

    private fun tagListUrl(page: Int, sort: String, tag: String): String =
        "$apiUrl/videos".toHttpUrl().newBuilder()
            .addQueryParameter("page", (page - 1).coerceAtLeast(0).toString())
            .addQueryParameter("limit", PAGE_SIZE.toString())
            .addQueryParameter("sort", sort)
            .addQueryParameter("tags", tag)
            .addQueryParameter("rating", "all")
            .build()
            .toString()

    private fun normalizeTag(raw: String): String =
        raw.trim().lowercase(Locale.US).replace(Regex("\\s+"), "_")

    /** Space-separated words become independent searches; keep their original order. */
    private fun splitSearchTerms(query: String): List<String> {
        val seen = HashSet<String>()
        val terms = ArrayList<String>()
        for (term in query.trim().split(Regex("[\\s\\u3000]+"))) {
            if (term.isEmpty()) continue
            if (seen.add(term.lowercase(Locale.US))) terms.add(term)
            if (terms.size >= MAX_SEARCH_TERMS) break
        }
        return terms
    }

    private fun tagSort(sortIndex: Int): String {
        val sort = SORT_VALUES.getOrNull(sortIndex) ?: SORT_VALUES[0]
        return if (sort == "relevance") "trending" else sort
    }

    /** /videos?tags= answers 500 for unknown names, so probe the public tag endpoint first. */
    private fun tagExists(tag: String): Boolean {
        if (tag.isEmpty()) return false
        tagLookupCache[tag]?.let { return it }
        val url = "$apiUrl/tags".toHttpUrl().newBuilder()
            .addPathSegment(tag)
            .build()
            .toString()
        val exists = try {
            client.newCall(GET(url, headers)).execute().use { response ->
                when {
                    response.isSuccessful -> true
                    response.code == 404 -> false
                    else -> return@use null
                }
            }
        } catch (e: Exception) {
            null
        }
        if (exists != null) tagLookupCache[tag] = exists
        return exists == true
    }

    /**
     * Space-separated terms (and the exact tag listing of a term that is a tag) are independent
     * search streams. Each can miss videos the others find, so pull them page by page, keep one
     * pending queue, drop every id already shown and hand AniYomi chunks of PAGE_SIZE videos.
     */
    private fun mergedSearchRequest(
        page: Int,
        query: String,
        terms: List<String>,
        sortIndex: Int,
        target: Int,
    ): Request {
        val cleanQuery = query.trim()
        val key = "$cleanQuery\u0000$sortIndex\u0000$target"
        synchronized(searchMergeLock) {
            val current = searchMergeState
            if (page <= 1 || current == null || current.key != key) {
                searchMergeGeneration++
                searchMergeState = MergedSearchState(
                    generation = searchMergeGeneration,
                    key = key,
                    query = cleanQuery,
                    sortIndex = sortIndex,
                    target = target,
                    streams = buildSearchStreams(terms),
                )
            }
            val state = searchMergeState!!
            // With every stream finished, fetch a completed stream once more; parse ignores that
            // answer and serves the items still buffered locally.
            val stream = nextSearchStream(state.streams) ?: state.streams.first()
            return GET(
                withMergedMarkers(streamUrl(stream, state), state, stream.index),
                apiHeaders(),
            )
        }
    }

    private fun buildSearchStreams(terms: List<String>): List<SearchStream> {
        val streams = ArrayList<SearchStream>()
        for (term in terms) {
            val tag = normalizeTag(term)
            if (tagExists(tag)) {
                streams.add(SearchStream(index = streams.size, term = term, tag = tag))
            }
            streams.add(SearchStream(index = streams.size, term = term, tag = null))
        }
        return streams
    }

    private fun streamUrl(stream: SearchStream, state: MergedSearchState): String {
        val tag = stream.tag
        return if (tag != null) {
            tagListUrl(stream.page, tagSort(state.sortIndex), tag)
        } else {
            searchUrl(
                stream.page,
                stream.term,
                SEARCH_SORT_VALUES.getOrNull(state.sortIndex).orEmpty(),
                state.target,
            )
        }
    }

    private fun nextSearchStream(streams: List<SearchStream>): SearchStream? =
        streams.filterNot { it.done }.minWithOrNull(
            compareBy<SearchStream> { it.page }.thenBy { it.index },
        )

    private fun withMergedMarkers(
        url: String,
        state: MergedSearchState,
        streamIndex: Int,
    ): String =
        url.toHttpUrl().newBuilder()
            .addQueryParameter(MARKER_MERGED, "1")
            .addQueryParameter(MARKER_QUERY, state.query)
            .addQueryParameter(MARKER_STREAM, streamIndex.toString())
            .addQueryParameter(MARKER_SORT_INDEX, state.sortIndex.toString())
            .addQueryParameter(MARKER_GENERATION, state.generation.toString())
            .build()
            .toString()

    private fun parseMergedSearch(response: Response): AnimesPage {
        val url = response.request.url
        synchronized(searchMergeLock) {
            val state = searchMergeState
            if (state == null ||
                url.queryParameter(MARKER_GENERATION) != state.generation.toString()
            ) {
                // A newer search replaced the state while this response was in flight.
                return parseList(response)
            }
            val streamIndex = url.queryParameter(MARKER_STREAM)?.toIntOrNull()
            if (streamIndex == null || state.streams.getOrNull(streamIndex) == null) {
                return parseList(response)
            }

            val streams = state.streams.map { it.copy() }
            val pending = ArrayDeque(state.pending)
            val added = LinkedHashSet<String>()
            val addPage: (AnimesPage) -> Unit = { page ->
                for (anime in page.animes) {
                    if (anime.url !in state.seen && added.add(anime.url)) {
                        pending.addLast(anime)
                    }
                }
            }

            val answerStream = streams[streamIndex]
            if (!answerStream.done) {
                val page = parseList(response)
                addPage(page)
                answerStream.page++
                answerStream.done = !page.hasNextPage
            }

            // Pull more pages until at least one item is left after the next chunk, so the
            // hasNext flag we report is backed by an item that is already buffered.
            var guard = 0
            while (pending.size <= PAGE_SIZE && guard < MAX_MERGE_PULLS) {
                val stream = nextSearchStream(streams) ?: break
                val page = fetchAnimesPage(streamUrl(stream, state))
                addPage(page)
                stream.page++
                stream.done = !page.hasNextPage
                guard++
            }

            val result = ArrayList<SAnime>(PAGE_SIZE)
            while (result.size < PAGE_SIZE && pending.isNotEmpty()) {
                result.add(pending.removeFirst())
            }
            val hasNext = pending.isNotEmpty() || streams.any { !it.done }

            state.streams = streams
            state.seen.addAll(added)
            state.pending.clear()
            state.pending.addAll(pending)
            return AnimesPage(result, hasNext)
        }
    }

    private fun fetchAnimesPage(url: String): AnimesPage {
        client.newCall(GET(url, apiHeaders())).execute().use { response ->
            val body = response.bodyString()
            if (!response.isSuccessful) {
                throw Exception(
                    "Iwara 搜索加载失败（HTTP ${response.code}）：${apiErrorMessage(body, response.code)}",
                )
            }
            return parseListBody(body)
        }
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

    private fun fetchUsers(query: String): JSONArray {
        val cached = userSearchCache[query]
        if (cached != null) return JSONArray(cached)
        val request = GET(userSearchUrl(1, query), apiHeaders())
        val body = client.newCall(request).execute().use { probe ->
            if (probe.isSuccessful) probe.bodyString() else "{}"
        }
        val users = JSONObject(body).optJSONArray("results") ?: JSONArray()
        userSearchCache[query] = users.toString()
        return users
    }

    /** Display-name matches for [query]; Iwara lets several accounts share one name. */
    private fun nameMatches(users: JSONArray, query: String): List<JSONObject> {
        val matches = ArrayList<JSONObject>()
        for (i in 0 until users.length()) {
            val user = users.optJSONObject(i) ?: continue
            if (user.optString("name").equals(query, true)) matches.add(user)
        }
        return matches
    }

    private fun findUser(users: JSONArray, query: String, usernameOnly: Boolean): JSONObject? {
        for (i in 0 until users.length()) {
            val user = users.optJSONObject(i) ?: continue
            if (user.optString("username").equals(query, true)) return user
            if (!usernameOnly && user.optString("name").equals(query, true)) return user
        }
        return null
    }

    /**
     * Resolves an author name to a single account. A name shared by several uploaders is
     * ambiguous and must not hijack the keyword results, so it only wins when one account has
     * uploads and the others have none.
     */
    private fun uniqueUploaderId(users: JSONArray, query: String): String? {
        var only: String? = null
        for (candidate in nameMatches(users, query).take(MAX_AUTHOR_PROBES)) {
            val id = candidate.optString("id")
            if (id.isBlank()) continue
            if (!authorHasUploads(id)) continue
            if (only != null) return null
            only = id
        }
        return only
    }

    /** Explicit author search: the first account of the query that actually has uploads. */
    private fun firstAuthorPage(users: JSONArray, query: String, page: Int): AnimesPage {
        val candidates = ArrayList<JSONObject>()
        findUser(users, query, usernameOnly = true)?.let { candidates.add(it) }
        candidates.addAll(nameMatches(users, query))
        for (i in 0 until users.length()) {
            users.optJSONObject(i)?.let { if (it !in candidates) candidates.add(it) }
        }
        for (candidate in candidates.take(MAX_AUTHOR_PROBES)) {
            val id = candidate.optString("id")
            if (id.isBlank()) continue
            val channel = authorVideosPage(id, page)
            if (channel.animes.isNotEmpty()) return channel
        }
        return AnimesPage(emptyList(), false)
    }

    /** "Has uploads" must ignore the private-video preference, or a private-only channel looks dead. */
    private fun authorHasUploads(userId: String): Boolean =
        authorResults(userId, 1).length() > 0

    /** Pages one uploader's videos; the API filters by user id, not by username. */
    private fun authorVideosPage(userId: String, page: Int): AnimesPage =
        authorResults(userId, page).toAnimesPage()

    private fun authorResults(userId: String, page: Int): JSONArray {
        if (userId.isBlank()) return JSONArray()
        val url = "$apiUrl/videos".toHttpUrl().newBuilder()
            .addQueryParameter("user", userId)
            .addQueryParameter("page", (page - 1).coerceAtLeast(0).toString())
            .addQueryParameter("limit", PAGE_SIZE.toString())
            .addQueryParameter("sort", "date")
            .build()
        val fetched = client.newCall(GET(url.toString(), apiHeaders())).execute()
        if (!fetched.isSuccessful) {
            fetched.close()
            return JSONArray()
        }
        return JSONObject(fetched.use { it.bodyString() }).optJSONArray("results") ?: JSONArray()
    }

    private fun parseList(response: Response): AnimesPage = parseListBody(response.bodyString())

    private fun parseListBody(body: String): AnimesPage {
        val root = JSONObject(body)
        val results = root.optJSONArray("results") ?: JSONArray()
        return results.toAnimesPage()
    }

    // ============================== Account ==============================

    private fun hasCredentials(): Boolean =
        loginEmail().isNotBlank() && loginPassword().isNotBlank()

    private fun loginEmail(): String =
        preferences.getString(KEY_LOGIN_EMAIL, "").orEmpty().trim()

    private fun loginPassword(): String =
        preferences.getString(KEY_LOGIN_PASSWORD, "").orEmpty()

    private fun subscribedVideosRequest(page: Int): Request {
        val url = listUrl(page, "date", "").toHttpUrl().newBuilder()
            .addQueryParameter("rating", "all")
            .addQueryParameter("subscribed", "true")
            .build()
        return GET(url.toString(), authHeaders(accessToken()))
    }

    private fun authHeaders(token: String): Headers = headers.newBuilder()
        .set("Authorization", "Bearer $token")
        .build()

    /** Uses the saved account for every API call that can expose login-only videos. */
    private fun apiHeaders(): Headers =
        if (hasCredentials()) authHeaders(accessToken()) else headers

    /**
     * Iwara's site exchanges the short-lived login token for an access token and refreshes that
     * access token every 10 minutes. Same flow here, cached in memory so each feed page does not
     * have to log in again.
     */
    private fun accessToken(): String {
        val email = loginEmail()
        val password = loginPassword()
        if (email.isBlank() || password.isBlank()) {
            throw Exception("请先在 Iwara 扩展设置填写登录邮箱和密码")
        }

        synchronized(authLock) {
            val key = "$email\u0000$password"
            if (authKey != key) {
                authKey = key
                authRefreshToken = null
                authAccessToken = null
                authAccessTokenExpiresAt = 0L
            }

            val now = System.currentTimeMillis()
            authAccessToken?.takeIf { now < authAccessTokenExpiresAt }?.let { return it }

            authRefreshToken?.takeIf { it.isNotBlank() }?.let { refreshToken ->
                try {
                    authAccessToken = exchangeAccessToken(refreshToken)
                    authAccessTokenExpiresAt = now + ACCESS_TOKEN_TTL_MS
                    return authAccessToken!!
                } catch (e: IwaraHttpException) {
                    if (!e.isCredentialRejected()) throw e
                    authRefreshToken = null
                }
            }

            authRefreshToken = login(email, password)
            authAccessToken = exchangeAccessToken(authRefreshToken!!)
            authAccessTokenExpiresAt = now + ACCESS_TOKEN_TTL_MS
            return authAccessToken!!
        }
    }

    private fun invalidateAccessToken() {
        synchronized(authLock) {
            authAccessToken = null
            authAccessTokenExpiresAt = 0L
        }
    }

    private fun login(email: String, password: String): String {
        val body = JSONObject()
            .put("email", email)
            .put("password", password)
            .toString()
        return postAuth("$apiUrl/user/login", body).optString("token")
            .takeIf { it.isNotBlank() }
            ?: throw Exception("Iwara 登录失败：响应中没有 token")
    }

    private fun exchangeAccessToken(refreshToken: String): String {
        return postAuth("$apiUrl/user/token", "", refreshToken).optString("accessToken")
            .takeIf { it.isNotBlank() }
            ?: throw Exception("Iwara 登录失败：响应中没有 accessToken")
    }

    private fun postAuth(url: String, body: String, bearer: String? = null): JSONObject {
        val requestHeaders = headers.newBuilder()
            .set("Content-Type", "application/json")
            .apply { if (bearer != null) set("Authorization", "Bearer $bearer") }
            .build()
        val request = Request.Builder()
            .url(url)
            .headers(requestHeaders)
            .post(body.toRequestBody(jsonMediaType))
            .build()
        client.newCall(request).execute().use { response ->
            val text = response.bodyString()
            if (!response.isSuccessful) {
                throw IwaraHttpException(
                    response.code,
                    text,
                    "Iwara 登录失败（HTTP ${response.code}）：${apiErrorMessage(text, response.code)}",
                )
            }
            return if (text.isBlank()) {
                JSONObject()
            } else {
                try {
                    JSONObject(text)
                } catch (e: Exception) {
                    throw Exception("Iwara 登录失败：服务器返回了无法解析的内容", e)
                }
            }
        }
    }

    private fun apiErrorMessage(body: String, code: Int): String {
        val message = runCatching { JSONObject(body).optString("message") }.getOrNull().orEmpty()
        return when (message) {
            "errors.invalidLogin" -> "邮箱或密码错误"
            "errors.incorrectPassword" -> "密码错误"
            "errors.invalidEmail" -> "邮箱无效"
            "errors.tooManyRequests" -> "请求过于频繁，请稍后再试"
            "errors.forbidden" -> "登录状态失效或没有权限"
            "errors.unauthorized" -> "登录状态失效"
            else -> message.ifBlank { "HTTP $code" }
        }
    }

    private class IwaraHttpException(
        val statusCode: Int,
        val errorBody: String,
        message: String,
    ) : Exception(message) {
        /** Cloudflare's HTML challenge is not an invalid token, so only JSON errors may retry. */
        fun isCredentialRejected(): Boolean =
            (statusCode == 401 || statusCode == 403) && errorBody.trimStart().startsWith("{")
    }

    /**
     * Iwara's index and uploader lists both hand out private videos (title, cover, counters);
     * only /video/{id} refuses them. They are dead entries, so they are marked here and can be
     * dropped with the preference below.
     */
    private fun JSONArray.toAnimesPage(): AnimesPage {
        val hidePrivate = preferences.getBoolean(KEY_HIDE_PRIVATE, false)
        val animes = ArrayList<SAnime>(length())
        for (i in 0 until length()) {
            val item = optJSONObject(i) ?: continue
            if (hidePrivate && item.optBoolean("private")) continue
            animes.add(item.toSAnime())
        }
        return AnimesPage(animes, length() >= PAGE_SIZE)
    }

    private fun JSONObject.toSAnime(): SAnime = SAnime.create().apply {
        val name = optStringOrNull("title") ?: "Iwara video"
        url = "/video/${optString("id")}"
        title = when {
            optBoolean("private") -> "【私有】$name"
            optBoolean("unlisted") -> "【不公开】$name"
            else -> name
        }
        thumbnail_url = thumbnailUrl()
        description = optStringOrNull("body")
        genre = tagList()
        author = optJSONObject("user")?.optString("name")?.ifBlank { null }
        status = SAnime.COMPLETED
    }

    // ============================== Details ==============================

    /** The app's WebView action uses this, so point it at the website instead of the API. */
    override fun getAnimeUrl(anime: SAnime): String =
        "$baseUrl/video/${anime.url.substringAfterLast('/')}"

    override fun animeDetailsRequest(anime: SAnime): Request =
        GET("$apiUrl/video/${anime.url.substringAfterLast('/')}", apiHeaders())

    override fun animeDetailsParse(response: Response): SAnime {
        val data = JSONObject(response.bodyString())
        if (!data.has("id")) throw Exception(invisibleReason(data))
        return SAnime.create().apply {
            url = "/video/${data.optString("id")}"
            title = data.optStringOrNull("title") ?: "Iwara video"
            description = data.buildDescription()
            genre = data.tagList()
            author = data.optJSONObject("user")?.optString("name")?.ifBlank { null }
            artist = data.optJSONObject("user")?.optString("username")?.ifBlank { null }
            thumbnail_url = data.thumbnailUrl()
            status = SAnime.COMPLETED
        }
    }

    /**
     * A private video answers `{"message":"errors.privateVideo","data":{"user":{...}}}`, so the
     * uploader is still known even though the video is not readable.
     */
    private fun invisibleReason(root: JSONObject): String {
        val error = root.optString("message").lowercase(Locale.US)
        val author = root.optJSONObject("data")?.optJSONObject("user")
            ?.optStringOrNull("name")
        val reason = when {
            "private" in error -> "私有视频，只有作者本人可见"
            "notfound" in error || "not_found" in error -> "视频不存在（可能已删除）"
            else -> "视频不可见（私密、已删除，或需要在设置里登录 Iwara 账号）"
        }
        return if (author == null) "Iwara: $reason" else "Iwara: $reason（作者：$author）"
    }

    /** The API dates everything in ISO-8601 UTC; the details page shows it as a plain date. */
    private fun JSONObject.buildDescription(): String {
        val body = optStringOrNull("body").orEmpty()
        val user = optJSONObject("user")
        val meta = ArrayList<String>()
        user?.optString("name")?.ifBlank { null }?.let { name ->
            val handle = user.optString("username")
            meta.add(if (handle.isBlank() || handle == name) "作者：$name" else "作者：$name (@$handle)")
        }
        formatDate(optString("createdAt"))?.let { meta.add("发布：$it") }
        val views = optInt("numViews", -1)
        val likes = optInt("numLikes", -1)
        if (views >= 0) {
            meta.add(
                buildString {
                    append("播放：")
                    append(String.format(Locale.US, "%,d", views))
                    if (likes >= 0) {
                        append(" · 喜欢：")
                        append(String.format(Locale.US, "%,d", likes))
                    }
                },
            )
        }
        optStringOrNull("rating")?.let { meta.add("分级：$it") }
        if (optBoolean("private")) meta.add("状态：私有（仅作者本人可见）")
        if (optBoolean("unlisted")) meta.add("状态：不公开（unlisted）")
        return (listOf(body).filter { it.isNotBlank() } + meta.joinToString("\n"))
            .joinToString("\n\n")
    }

    private fun parseDate(iso: String?): Long? {
        if (iso.isNullOrBlank()) return null
        return try {
            val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            format.timeZone = TimeZone.getTimeZone("UTC")
            format.parse(iso)?.time
        } catch (e: Exception) {
            null
        }
    }

    private fun formatDate(iso: String?): String? = parseDate(iso)?.let {
        SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(it))
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request = animeDetailsRequest(anime)

    override fun episodeListParse(response: Response): List<SEpisode> {
        val data = JSONObject(response.bodyString())
        val id = data.optString("id").ifBlank {
            response.request.url.pathSegments.lastOrNull().orEmpty()
        }
        if (id.isBlank()) return emptyList()
        // Feed the real upload time, otherwise the app shows "today" for every video.
        val uploaded = parseDate(data.optString("createdAt")) ?: 0L
        return listOf(
            SEpisode.create().apply {
                url = "/video/$id"
                name = "Video"
                episode_number = 1f
                date_upload = uploaded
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
            client.newCall(GET("$apiUrl/video/$videoId", apiHeaders())).awaitSuccess().bodyString(),
        )

        val fileUrl = detail.optStringOrNull("fileUrl")
        if (fileUrl.isNullOrBlank()) {
            throw Exception("Iwara: 视频不可用（可能已删除、私密，或需要在设置里登录 Iwara 账号）")
        }

        val url = fileUrl.toHttpUrl()
        val expires = url.queryParameter("expires").orEmpty()
        val lastSegment = url.pathSegments.lastOrNull().orEmpty()
        val fileHeaders = apiHeaders().newBuilder()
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

            // mpv 走系统 DNS，用不了插件 OkHttp 的自定义 Dns；改走本地回环中转（含 CF 直连）。
            val rawUrl = if (view.startsWith("//")) "https:$view" else view
            videos.add(
                Video(
                    videoUrl = IwaraLocalProxy.wrap(rawUrl),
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
        AnimeFilter.Header("搜索框输入标签名会自动按该标签精确搜索；下面的标签留空即可"),
        TagFilter("按标签搜索（留空用搜索框）"),
        AnimeFilter.Header("搜作者：输入作者名/用户名，直接列出该作者的投稿"),
        TargetFilter("搜索目标", TARGET_LABELS),
    )

    internal class SortFilter(name: String, labels: Array<String>) :
        AnimeFilter.Select<String>(name, labels)

    internal class TagFilter(name: String) : AnimeFilter.Text(name)

    internal class TargetFilter(name: String, labels: Array<String>) :
        AnimeFilter.Select<String>(name, labels)

    // ============================== Preferences ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addEditTextPreference(
            key = KEY_LOGIN_EMAIL,
            default = "",
            title = "Iwara 登录邮箱",
            summary = "Iwara 网站的登录邮箱（不是 AniYomi 账号）。填好邮箱和密码并刷新「最近更新」后，会改为显示订阅作者的更新；留空仍显示全站最新",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
        )
        screen.addEditTextPreference(
            key = KEY_LOGIN_PASSWORD,
            default = "",
            title = "Iwara 密码",
            summary = "只保存在本机扩展设置里，用来登录 Iwara 并读取订阅",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        )

        SwitchPreferenceCompat(screen.context).apply {
            key = KEY_HIDE_PRIVATE
            title = "隐藏私有视频"
            summary = "私有视频只有作者本人能看，打开后在搜索/列表里不显示。关闭时会标成【私有】"
            setDefaultValue(false)
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = KEY_POPULAR_TITLE_FILTERS
            title = "标题过滤词"
            summary = filterSummary(preferences.getString(KEY_POPULAR_TITLE_FILTERS, "").orEmpty())
            setDefaultValue("")
            dialogMessage = "标题包含任意一个词时隐藏（不区分大小写）。多个词用逗号分隔；留空不过滤。对热门和最近更新列表生效。"
            setOnPreferenceChangeListener { preference, newValue ->
                preference.summary = filterSummary(newValue.toString())
                true
            }
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = KEY_TAG_FILTERS
            title = "标签过滤词"
            summary = filterSummary(preferences.getString(KEY_TAG_FILTERS, "").orEmpty())
            setDefaultValue("")
            dialogMessage = "视频标签包含任意一个词时隐藏（不区分大小写）。多个词用逗号分隔；留空不过滤。对热门和最近更新列表生效。"
            setOnPreferenceChangeListener { preference, newValue ->
                preference.summary = filterSummary(newValue.toString())
                true
            }
        }.also(screen::addPreference)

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

    /** Hides matching titles/tags from the public hot feed and the latest/subscribed feed. */
    private fun applyListFilters(page: AnimesPage): AnimesPage {
        val titleFilters = titleFilters()
        val tagFilters = tagFilters()
        if (titleFilters.isEmpty() && tagFilters.isEmpty()) return page
        return AnimesPage(
            page.animes.filterNot { anime ->
                titleFilters.any { anime.title.contains(it, ignoreCase = true) } ||
                    tagFilters.any { filter ->
                        anime.genre.orEmpty()
                            .split(',')
                            .any { tag -> tag.trim().contains(filter, ignoreCase = true) }
                    }
            },
            page.hasNextPage,
        )
    }

    private fun titleFilters(): List<String> =
        splitTitleFilters(preferences.getString(KEY_POPULAR_TITLE_FILTERS, "").orEmpty())

    private fun tagFilters(): List<String> =
        splitTitleFilters(preferences.getString(KEY_TAG_FILTERS, "").orEmpty())

    private fun filterSummary(raw: String): String {
        val count = splitTitleFilters(raw).size
        return if (count == 0) {
            "热门和最近更新生效；用逗号分隔多个词，留空不过滤"
        } else {
            "热门和最近更新生效；已设置 $count 个词"
        }
    }

    private fun splitTitleFilters(raw: String): List<String> =
        raw.split(',', '，', ';', '；', '\n', '\r')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase(Locale.US) }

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
            // App 的图片加载器同样走系统 DNS，绕不过 DNS 污染，改走本地回环中转。
            IwaraLocalProxy.wrap("https://files.iwara.tv/image/original/$id/thumbnail-00.jpg")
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

    private class MergedSearchState(
        val generation: Long,
        val key: String,
        val query: String,
        val sortIndex: Int,
        val target: Int,
        var streams: List<SearchStream>,
    ) {
        val seen = HashSet<String>()
        val pending = ArrayDeque<SAnime>()
    }

    private data class SearchStream(
        val index: Int,
        val term: String,
        val tag: String?,
        var page: Int = 1,
        var done: Boolean = false,
    )

    private fun sha1(input: String): String = MessageDigest.getInstance("SHA-1")
        .digest(input.toByteArray())
        .joinToString("") { "%02x".format(it) }

    companion object {
        private const val PAGE_SIZE = 32
        private const val KEY_HIDE_PRIVATE = "hide_private"
        private const val KEY_POPULAR_TITLE_FILTERS = "popular_title_filters"
        private const val KEY_TAG_FILTERS = "tag_filters"
        private const val KEY_LOGIN_EMAIL = "login_email"
        private const val KEY_LOGIN_PASSWORD = "login_password"
        private const val ACCESS_TOKEN_TTL_MS = 8 * 60 * 1000L
        private const val USER_LIMIT = 10
        private const val MAX_AUTHOR_PROBES = 6
        private const val MAX_SEARCH_TERMS = 8
        private const val X_VERSION_SALT = "mSvL05GfEmeEmsEYfGCnVpEjYgTJraJN"

        // iwara 的 WAF 对非浏览器 UA 直接 403（Just a moment），必须用完整 Chrome UA。
        internal const val CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/149.0.0.0 Safari/537.36"

        // Markers carried on our own requests so the parse step knows which index answered.
        private const val MARKER_TARGET = "__target"
        private const val MARKER_PAGE = "__page"
        private const val MARKER_MERGED = "__merged"
        private const val MARKER_QUERY = "__query"
        private const val MARKER_STREAM = "__stream"
        private const val MARKER_SORT_INDEX = "__sort_index"
        private const val MARKER_GENERATION = "__gen"
        private const val MAX_MERGE_PULLS = 100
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
