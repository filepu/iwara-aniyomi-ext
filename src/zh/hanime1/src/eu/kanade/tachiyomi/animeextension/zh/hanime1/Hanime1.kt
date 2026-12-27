package eu.kanade.tachiyomi.animeextension.zh.hanime1

import android.util.Log
import androidx.preference.ListPreference
import androidx.preference.SwitchPreferenceCompat
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.utils.AnimeHttpLegacySource
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Cookie
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Locale

enum class FilterUpdateState {
    NONE,
    UPDATING,
    COMPLETED,
    FAILED,
}

@Source
abstract class Hanime1 :
    AnimeHttpLegacySource(),
    ConfigurableAnimeSource {
    override val supportsLatest: Boolean
        get() = true

    /**
     * 站点在 Cloudflare 后面，系统 DNS 对 hanime1.me 返回的是被污染的假 IP，
     * 直接连根本到不了服务器。这里把域名固定到一组实测可用的 Cloudflare 边缘 IP，
     * TCP 直连该 IP，但 TLS SNI 与 HTTP Host 仍为 hanime1.me，由边缘按域名回源。
     */
    override val client = network.client.newBuilder()
        .dns(Hanime1Dns)
        .addInterceptor(::checkFiltersInterceptor)
        .build()

    /**
     * Cloudflare WAF 会拦截非浏览器 UA（curl / okhttp / Python 等一律 403），
     * 只有完整浏览器 UA 才能拿到正常页面，因此伪装成桌面 Chrome。
     */
    override fun headersBuilder() = super.headersBuilder()
        .set("User-Agent", CHROME_UA)
        .set("Accept-Language", "zh-CN,zh;q=0.9")

    private val preferences by getPreferencesLazy()

    private var filterUpdateState = FilterUpdateState.NONE
    private val uploadDateFormat: SimpleDateFormat by lazy {
        SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
    }

    override fun animeDetailsParse(response: Response): SAnime {
        val doc = response.useAsJsoup()
        return SAnime.create().apply {
            genre = doc.select(".single-video-tag").not("[data-toggle]").eachText()
                // Convert `# 博麗靈夢`, `1080p (1)` to `博麗靈夢`, `1080p`
                .joinToString { it.removePrefix("# ").replace(REGEX_VIDEO_TAG_SUFFIX, "") }
            author = doc.select("#video-artist-name").text()
            val realTitle = doc.select("#shareBtn-title").text().takeIf { it.isNotBlank() }
                ?: doc.select("meta[property=og:title]").attr("content").takeIf { it.isNotBlank() }
            // Leave the title empty when unavailable so the details page falls back to the title from the list page.
            title = realTitle?.appendInvisibleChar() ?: ""
            description = doc.select("meta[property=og:description]").attr("content")
            thumbnail_url = doc.select("meta[property=og:image]").attr("content")
            val type = doc.select("a#video-artist-name + a").text().trim()
            if ((type == "裏番" || type == "泡麵番") && realTitle != null) {
                // Use the series cover image for bangumi entries instead of the episode image.
                runBlocking {
                    try {
                        val animesPage =
                            getSearchAnime(
                                1,
                                realTitle,
                                AnimeFilterList(GenreFilter(arrayOf("", type)).apply { state = 1 }),
                            )
                        thumbnail_url = animesPage.animes.firstOrNull()?.thumbnail_url
                    } catch (e: Exception) {
                        Log.e(name, "Failed to get bangumi cover image", e)
                    }
                }
            }
        }
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val jsoup = response.useAsJsoup()

        // `#playlist-scroll` is the site's "related / playlist" rail: it lists the uploader's other
        // videos (and the whole series for bangumi), so using it here turned one video into a
        // dozens-of-episodes entry. Default to a single episode for the current page.
        if (preferences.getBoolean(PREF_KEY_SINGLE_VIDEO, true)) {
            val title = jsoup.select("#shareBtn-title").text().takeIf { it.isNotBlank() }
                ?: jsoup.select("meta[property=og:title]").attr("content").takeIf { it.isNotBlank() }
                ?: ""
            return listOf(
                SEpisode.create().apply {
                    setUrlWithoutDomain(response.request.url.toString())
                    episode_number = 1f
                    name = title
                    date_upload = uploadDateFormat.tryParse(
                        REGEX_UPLOAD_DATE.find(jsoup.select("#shareBtn-title + div").text())?.value,
                    )
                },
            )
        }

        val nodes = jsoup.select("#playlist-scroll").first()!!.select(">div")
        return nodes.mapIndexed { index, element ->
            SEpisode.create().apply {
                val href = element.select(".thumb-container a").attr("href")
                setUrlWithoutDomain(href)
                episode_number = (nodes.size - index).toFloat()
                name = element.select(".video-title").text()
                if (response.request.url.resolve(href) == response.request.url) {
                    // current video, parse `觀看次數：362.5萬次 2025-12-26` to upload date
                    date_upload = uploadDateFormat.tryParse(REGEX_UPLOAD_DATE.find(jsoup.select("#shareBtn-title + div").text())?.value)
                }
            }
        }
    }

    override fun videoListParse(response: Response): List<Video> {
        val doc = response.useAsJsoup()
        val sourceList = doc.select("video source")
        val preferQuality = preferences.getString(PREF_KEY_VIDEO_QUALITY, DEFAULT_QUALITY)
        return sourceList.map {
            val quality = it.attr("size")
            val url = it.attr("src")
            Video(videoUrl = url, videoTitle = "${quality}P")
        }.sortedByDescending { preferQuality == it.videoTitle }
            .ifEmpty {
                // Try to find the source from the script content.
                val videoUrl = doc.select("script:containsData(source)").first()!!.data()
                    .substringAfter("source = '").substringBefore("'")
                listOf(Video(videoUrl = videoUrl, videoTitle = "Raw"))
            }
    }

    override fun latestUpdatesParse(response: Response): AnimesPage = searchAnimeParse(response)

    override fun latestUpdatesRequest(page: Int) = searchAnimeRequest(page, "", AnimeFilterList())

    override fun popularAnimeParse(response: Response): AnimesPage = searchAnimeParse(response)

    override fun popularAnimeRequest(page: Int) = searchAnimeRequest(page, "", AnimeFilterList(HotFilter))

    /**
     * On the details page, the episode title is calculated as `SEpisode.name.removePrefix(SAnime.title)`.
     * If [SEpisode.name] is identical to [SAnime.title], the episode title becomes empty. To avoid this issue,
     * we use this method to append an invisible character to [SAnime.title].
     */
    private fun String.appendInvisibleChar(): String = "${this}\u200B"

    override fun searchAnimeParse(response: Response): AnimesPage {
        val jsoup = response.useAsJsoup()
        val nodes = jsoup.select(".horizontal-row .video-item-container:not(:has(a.video-link[target]))")
        val list = if (nodes.isNotEmpty()) {
            nodes.map {
                SAnime.create().apply {
                    setUrlWithoutDomain(it.select("a.video-link").attr("href"))
                    thumbnail_url = it.select(".main-thumb").attr("abs:src")
                    title = it.select(".title").text().appendInvisibleChar()
                    author = it.select(".subtitle").text().split("•").getOrNull(0)?.trim()
                }
            }
        } else {
            jsoup.select("a:not([target]) > .search-videos").map {
                SAnime.create().apply {
                    setUrlWithoutDomain(it.parent()!!.attr("href"))
                    thumbnail_url = it.select("img").attr("src")
                    title = it.select(".home-rows-videos-title").text().appendInvisibleChar()
                }
            }
        }
        val nextPage = jsoup.select("li.page-item a.page-link[rel=next]")
        return AnimesPage(list, nextPage.isNotEmpty())
    }

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val searchUrl = baseUrl.toHttpUrl().newBuilder().addPathSegment("search")
        if (query.isNotEmpty()) {
            searchUrl.addQueryParameter("query", query)
        }
        val timeFilters = mutableListOf<TimeFilter>()
        filters.list.flatMap {
            when (it) {
                is TagsFilter -> {
                    it.state.flatMap { inner ->
                        if (inner is CategoryFilter) {
                            inner.state
                        } else {
                            listOf(inner)
                        }
                    }
                }

                is AnimeFilter.Group<*> -> it.state
                else -> listOf(it)
            }
        }.forEach {
            when (it) {
                is QueryFilter -> {
                    if (it.selected.isNotEmpty()) {
                        searchUrl.addQueryParameter(it.key, it.selected)
                    }
                }

                is BroadMatchFilter -> {
                    if (it.state) {
                        searchUrl.addQueryParameter(it.key, "on")
                    }
                }

                is TagFilter -> {
                    if (it.state) {
                        searchUrl.addQueryParameter(it.key, it.name)
                    }
                }

                is TimeFilter -> {
                    timeFilters.add(it)
                }

                else -> {}
            }
        }
        if (timeFilters.isNotEmpty()) {
            timeFilters.sort()
            timeFilters.joinToString(separator = "") { it.selected }.let {
                searchUrl.addEncodedQueryParameter("date", it)
            }
        }
        if (page > 1) {
            searchUrl.addQueryParameter("page", "$page")
        }
        return GET(searchUrl.build())
    }

    private fun checkFiltersInterceptor(chain: Interceptor.Chain): Response {
        if (filterUpdateState == FilterUpdateState.NONE) {
            updateFilters()
        }
        return chain.proceed(chain.request())
    }

    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.IO) }

    private fun updateFilters() {
        filterUpdateState = FilterUpdateState.UPDATING
        val exceptionHandler =
            CoroutineExceptionHandler { _, _ -> filterUpdateState = FilterUpdateState.FAILED }
        scope.launch(exceptionHandler) {
            val jsoup = client.newCall(GET("$baseUrl/search")).awaitSuccess().useAsJsoup()
            val genreList = jsoup.select("div.genre-option div.hentai-sort-options").eachText()
            val sortList =
                jsoup.select("div.hentai-sort-options-wrapper div.hentai-sort-options").eachText()
            val yearList = jsoup.select("select#date-year option").eachAttr("value")
                .map { it.ifEmpty { "全部年份" } }
            val monthList = jsoup.select("select#date-month option").eachAttr("value")
                .map { it.ifEmpty { "全部月份" } }
            val categoryDict = mutableMapOf<String, MutableList<String>>()
            var currentKey = ""
            jsoup.select("div#tags div.modal-body").first()?.children()?.forEach {
                if (it.tagName() == "h5") {
                    currentKey = it.text()
                }
                if (it.tagName() == "label") {
                    if (currentKey in categoryDict) {
                        categoryDict[currentKey]
                    } else {
                        categoryDict[currentKey] = mutableListOf()
                        categoryDict[currentKey]
                    }!!.add(it.select("input[name]").attr("value"))
                }
            }
            preferences.edit().putString(PREF_KEY_GENRE_LIST, genreList.joinToString())
                .putString(PREF_KEY_SORT_LIST, sortList.joinToString())
                .putString(PREF_KEY_YEAR_LIST, yearList.joinToString())
                .putString(PREF_KEY_MONTH_LIST, monthList.joinToString())
                .putString(PREF_KEY_CATEGORY_LIST, categoryDict.toJsonString()).apply()
            filterUpdateState = FilterUpdateState.COMPLETED
        }
    }

    private fun <T : AnimeFilter.Select<*>> createFilter(
        prefKey: String,
        block: (Array<String>) -> T,
    ): T {
        val savedOptions = preferences.getString(prefKey, "")
        if (savedOptions.isNullOrEmpty()) {
            return block(emptyArray())
        }
        return block(savedOptions.split(", ").toTypedArray())
    }

    private fun createCategoryFilters(): List<AnimeFilter<out Any>> {
        val result = mutableListOf<AnimeFilter<out Any>>(
            BroadMatchFilter(),
        )
        val savedCategories = preferences.getString(PREF_KEY_CATEGORY_LIST, "")
        if (savedCategories.isNullOrEmpty()) {
            return result
        }
        savedCategories.parseAs<Map<String, List<String>>>().forEach {
            result.add(CategoryFilter(it.key, it.value.map { value -> TagFilter("tags[]", value) }))
        }
        return result
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        createFilter(PREF_KEY_GENRE_LIST) { GenreFilter(it) },
        createFilter(PREF_KEY_SORT_LIST) { SortFilter(it) },
        DateFilter(
            createFilter(PREF_KEY_YEAR_LIST) { YearFilter(it) },
            createFilter(PREF_KEY_MONTH_LIST) { MonthFilter(it) },
        ),
        TagsFilter(createCategoryFilters()),
    )

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.apply {
            addPreference(
                ListPreference(context).apply {
                    key = PREF_KEY_VIDEO_QUALITY
                    title = "設置首選畫質"
                    entries = arrayOf("1080P", "720P", "480P")
                    entryValues = entries
                    setDefaultValue(DEFAULT_QUALITY)
                    summary =
                        "當前選擇：${preferences.getString(PREF_KEY_VIDEO_QUALITY, DEFAULT_QUALITY)}"
                    setOnPreferenceChangeListener { _, newValue ->
                        summary = "當前選擇：${newValue as String}"
                        true
                    }
                },
            )
            addPreference(
                SwitchPreferenceCompat(context).apply {
                    key = PREF_KEY_SINGLE_VIDEO
                    title = "只顯示當前影片"
                    summary = "開：詳情頁只有這一部；關：把下方「相關影片/播放清單」也當成劇集列出來"
                    setDefaultValue(true)
                },
            )
            addPreference(
                ListPreference(context).apply {
                    key = PREF_KEY_LANG
                    title = "設置首選語言"
                    summary = "該設置僅影響影片字幕"
                    entries = arrayOf("繁體中文", "簡體中文")
                    entryValues = arrayOf("zh-CHT", "zh-CHS")
                    setOnPreferenceChangeListener { _, newValue ->
                        val baseHttpUrl = baseUrl.toHttpUrl()
                        client.cookieJar.saveFromResponse(
                            baseHttpUrl,
                            listOf(
                                Cookie.parse(
                                    baseHttpUrl,
                                    "user_lang=${newValue as String}",
                                )!!,
                            ),
                        )
                        true
                    }
                },
            )
        }
    }

    companion object {
        const val PREF_KEY_SINGLE_VIDEO = "PREF_KEY_SINGLE_VIDEO"

        const val PREF_KEY_VIDEO_QUALITY = "PREF_KEY_VIDEO_QUALITY"
        const val PREF_KEY_LANG = "PREF_KEY_LANG"

        const val PREF_KEY_GENRE_LIST = "PREF_KEY_GENRE_LIST"
        const val PREF_KEY_SORT_LIST = "PREF_KEY_SORT_LIST"
        const val PREF_KEY_YEAR_LIST = "PREF_KEY_YEAR_LIST"
        const val PREF_KEY_MONTH_LIST = "PREF_KEY_MONTH_LIST"
        const val PREF_KEY_CATEGORY_LIST = "PREF_KEY_CATEGORY_LIST"

        const val DEFAULT_QUALITY = "1080P"

        private const val CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/149.0.0.0 Safari/537.36"

        private val REGEX_UPLOAD_DATE = Regex("""\d{4}-\d{2}-\d{2}""")
        private val REGEX_VIDEO_TAG_SUFFIX = Regex(""" \(\d+\)$""")
    }
}

/**
 * 绕过 hanime1.me 的 DNS 污染：系统 DNS 会返回无关网段的假 IP，
 * 这里对站点域名固定返回一组实测可用的 Cloudflare 边缘 IP。
 *
 * 这些 IP 都能以 SNI=hanime1.me 命中站点同一张证书（Cloudflare 按 SNI 回源），
 * 所以不需要和权威 A 记录完全一致；其它域名（视频/图片 CDN 等）系统 DNS 正常，
 * 直接回退到 [Dns.SYSTEM]。
 */
private object Hanime1Dns : Dns {
    private val BUILT_IN_HOSTS = listOf("hanime1.me", "www.hanime1.me").associateWith {
        listOf(
            "104.26.8.104",
            "104.26.9.104",
            "172.67.74.156",
            "104.19.0.1",
            "172.64.229.154",
        )
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val ips = BUILT_IN_HOSTS[hostname.lowercase()] ?: return Dns.SYSTEM.lookup(hostname)
        return ips.map { ip ->
            InetAddress.getByAddress(hostname, ip.split('.').map { it.toInt().toByte() }.toByteArray())
        }
    }
}
