package eu.kanade.tachiyomi.animeextension.all.bepisdb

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
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.applicationContext
import keiyoushi.utils.parseAs
import kotlinx.serialization.json.Json
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import java.util.Locale

/**
 * BepisDB 的 Koikatsu 卡片库。
 *
 * - 列表、搜索和详情都使用站点的公开前端接口。
 * - 一张卡片是一个条目；完整卡片 PNG 和缩略图作为两个播放源。
 * - 卡片文件是静态图片，不是视频；完整文件较大，可先看预览图。
 */
@Source
class BepisDB(
    override val lang: String,
    override val id: Long,
) : AniSource() {

    override val name = "BepisDB Koikatsu"
    override val baseUrl = "https://db.bepis.moe"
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

    private val apiHeaders: Headers by lazy {
        headers.newBuilder()
            .set("Accept", "application/json, text/plain;q=0.9, */*;q=0.8")
            .set("Referer", "$baseUrl/koikatsu")
            .build()
    }

    // ============================== 列表 ==============================

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", webViewUserAgent)
        .set("Referer", "$baseUrl/koikatsu")
        .set("Accept", "application/json, text/html;q=0.9, */*;q=0.8")
        .set("Accept-Language", "en-US,en;q=0.9")

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header(
            "热门 = 全站最多下载，最近更新 = 最新上传。搜索字段可在下方切换；" +
                "标签使用站点英文标签名，例如 hatsune_miku。",
        ),
        AnimeFilter.Header(
            "每张卡片是一个条目。剧集里提供“完整卡片 PNG”和“预览图”；卡片文件是静态图片，不是视频。",
        ),
        SearchFieldFilter(),
        SortFilter(),
    )

    override suspend fun getPopularAnime(page: Int): AnimesPage =
        searchPage(page, ORDER_POPULAR, null, "")

    override suspend fun getLatestUpdates(page: Int): AnimesPage =
        searchPage(page, ORDER_LATEST, null, "")

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val field = searchFieldOf(filters)
        val order = sortOf(filters)
        val raw = query.trim()
        val keyword = when (field) {
            "tags" -> raw.replace(Regex("""\s+"""), "_")
            else -> raw
        }
        return searchPage(page, order, field, keyword)
    }

    private suspend fun searchPage(
        page: Int,
        order: String,
        field: String?,
        keyword: String,
    ): AnimesPage {
        if (page < 1 || page > MAX_PAGES) return AnimesPage(emptyList(), false)
        val payload = fetchSearch(searchUrl(page, order, field, keyword))
        val pages = if (payload.searchHitCount > 0) {
            minOf((payload.searchHitCount + PAGE_SIZE - 1) / PAGE_SIZE, MAX_PAGES)
        } else {
            0
        }
        return AnimesPage(payload.cards.map(::toAnime), page < pages)
    }

    private fun searchUrl(
        page: Int,
        order: String,
        field: String?,
        keyword: String,
    ): HttpUrl {
        val builder = "$baseUrl/api/frontend/search".toHttpUrl().newBuilder()
            .addQueryParameter("cardType", CARD_TYPE)
            .addQueryParameter("orderType", order)
        if (page > 1) builder.addQueryParameter("page", page.toString())
        if (!field.isNullOrBlank() && keyword.isNotBlank()) {
            builder.addQueryParameter(field, keyword)
        }
        return builder.build()
    }

    private fun toAnime(card: BepisCard): SAnime {
        val data = card.cardData
        val tags = tagNames(card)
        val uploader = card.uploader?.username?.trim()?.takeIf { it.isNotEmpty() }
        return SAnime.create().apply {
            url = cardPath(card.id)
            title = titleOf(card)
            author = uploader ?: "BepisDB"
            genre = tags.take(4).joinToString(", ").ifBlank { "Koikatsu" }
            thumbnail_url = thumbnailUrl(card.id)
            description = buildString {
                append("BepisDB Koikatsu")
                if (!uploader.isNullOrBlank()) append(" · 上传者：").append(uploader)
                append(" · ").append(card.downloadCount).append(" 次下载")
                card.dateCreatedUtc?.take(10)?.let { append(" · ").append(it) }
                data?.gameType?.let { append("\n版本：").append(gameTypeName(it)) }
                if (tags.isNotEmpty()) append("\n标签：").append(tags.take(8).joinToString(", "))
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

        val id = parseCardId(anime.url)
            ?: throw Exception("BepisDB：无法识别卡片地址，请刷新列表后重试。")
        val card = if (fetchDetails) fetchCard(id) else null
        val newAnime = card?.let(::toDetailedAnime) ?: anime
        val newEpisodes = if (fetchEpisodes) listOf(episodeFor(id)) else episodes
        return SAnimeUpdate(newAnime, newEpisodes)
    }

    private suspend fun fetchCard(id: Long): BepisCard {
        val url = "$baseUrl/api/frontend/cardPage".toHttpUrl().newBuilder()
            .addQueryParameter("cardType", CARD_TYPE)
            .addQueryParameter("id", id.toString())
            .build()
        val body = getApiJson(url)
        val payload = body.parseAs<BepisCardPageResponse>(json)
        val card = payload.data?.card
        if (payload.type != "success" || card == null) {
            val error = payload.error?.trim()?.takeIf { it.isNotEmpty() }
            throw Exception("BepisDB：${error ?: "卡片不存在或已被删除。"}")
        }
        return card
    }

    private fun toDetailedAnime(card: BepisCard): SAnime {
        val data = card.cardData
        val tags = tagNames(card)
        val uploader = card.uploader?.username?.trim()?.takeIf { it.isNotEmpty() }
        val creators = data?.authorHistory
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() && it != "Anonymous" && it != "[Unknown]" }
            ?.distinct()
            ?.take(12)
            .orEmpty()
        val bio = plainText(data?.bio)

        return SAnime.create().apply {
            url = cardPath(card.id)
            title = titleOf(card)
            author = uploader ?: creators.firstOrNull() ?: "BepisDB"
            genre = tags.take(4).joinToString(", ").ifBlank { "Koikatsu" }
            thumbnail_url = thumbnailUrl(card.id)
            description = buildString {
                append("BepisDB Koikatsu")
                card.dateCreatedUtc?.take(16)?.replace('T', ' ')?.let {
                    append(" · ").append(it).append(" UTC")
                }
                if (!uploader.isNullOrBlank()) append("\n上传者：").append(uploader)
                data?.gender?.takeIf { it.isNotBlank() }?.let { append("\n性别：").append(it) }
                data?.gameType?.let { append("\n游戏版本：").append(gameTypeName(it)) }
                data?.personality?.let { value ->
                    if (value in PERSONALITY_NAMES.indices) {
                        append("\n性格：").append(PERSONALITY_NAMES[value])
                    }
                }
                append("\nMOD：").append(if (data?.isModded == true) "含 MOD" else "未标注 MOD")
                if (creators.isNotEmpty()) append("\n原作者：").append(creators.joinToString("、"))
                append("\n下载：").append(card.downloadCount)
                append(" · 票数：").append(card.votes)
                append(" · 文件：").append(humanSize(card.fileSize))
                if (tags.isNotEmpty()) append("\n标签：").append(tags.joinToString(", "))
                if (bio.isNotBlank()) append("\n\n").append(bio.take(DESCRIPTION_LIMIT))
                append("\n\n剧集里的“完整卡片 PNG”是站点原始文件，不是视频；可先用“预览图”快速查看。")
                append("\n原帖：").append(baseUrl).append(cardPath(card.id))
            }
            status = SAnime.COMPLETED
            update_strategy = AnimeUpdateStrategy.ONLY_FETCH_ONCE
            initialized = false
        }
    }

    private fun episodeFor(id: Long): SEpisode = SEpisode.create().apply {
        url = cardPath(id)
        name = "卡片文件 / 预览"
        episode_number = 1f
        scanlator = NAME
    }

    // ============================== 播放 ==============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val id = parseCardId(episode.url) ?: return emptyList()
        return listOf(Hoster(hosterUrl = id.toString(), hosterName = NAME))
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val id = hoster.hosterUrl.toLongOrNull()
            ?: parseCardId(hoster.hosterUrl)
            ?: return emptyList()
        if (id <= 0) return emptyList()
        return listOf(
            Video(
                videoUrl = fullUrl(id),
                videoTitle = "完整卡片 PNG",
                headers = mediaHeaders(id),
                preferred = true,
            ),
            Video(
                videoUrl = thumbnailUrl(id),
                videoTitle = "预览图 WebP",
                headers = mediaHeaders(id),
            ),
        )
    }

    // ============================== 网络 ==============================

    private suspend fun fetchSearch(url: HttpUrl): BepisSearchData {
        val body = getApiJson(url)
        val payload = body.parseAs<BepisSearchResponse>(json)
        val data = payload.data
        if (payload.type != "success" || data == null) {
            val error = payload.error?.trim()?.takeIf { it.isNotEmpty() }
            throw Exception("BepisDB：${error ?: "搜索接口返回异常。"}")
        }
        return data
    }

    private suspend fun getApiJson(url: HttpUrl): String {
        val response = client.get(
            url,
            apiHeaders,
            cacheControl = CacheControl.FORCE_NETWORK,
            ensureSuccess = false,
        )
        return response.use { res ->
            val code = res.code
            val body = res.body.string()
            if (code == 403) throw Exception(CLOUDFLARE_MESSAGE)
            if (!res.isSuccessful) {
                val error = runCatching { body.parseAs<BepisApiError>(json).error }.getOrNull()
                if (error == "Card not found") {
                    throw Exception("BepisDB：卡片不存在或已被删除。")
                }
                throw Exception(
                    "BepisDB：" + (error?.trim()?.takeIf { it.isNotEmpty() }
                        ?: "接口请求失败（HTTP $code）"),
                )
            }
            checkHtmlChallenge(body)
            body
        }
    }

    private fun checkHtmlChallenge(body: String) {
        val head = body.take(3000)
        if (head.contains("Just a moment", ignoreCase = true) ||
            head.contains("Attention Required", ignoreCase = true) ||
            head.contains("cf-chl", ignoreCase = true) ||
            head.trimStart().startsWith("<!doctype", ignoreCase = true)
        ) {
            throw Exception(CLOUDFLARE_MESSAGE)
        }
    }

    // ============================== 解析工具 ==============================

    private fun parseCardId(url: String): Long? =
        CARD_ID_REGEX.find(url)?.groupValues?.get(1)?.toLongOrNull()

    private fun cardPath(id: Long): String = "/koikatsu/view/$id"

    private fun paddedId(id: Long): String = id.toString().padStart(6, '0')

    private fun thumbnailUrl(id: Long): String =
        "$baseUrl/card/thumb/${CARD_TYPE}_${paddedId(id)}_thumb.webp"

    private fun fullUrl(id: Long): String =
        "$baseUrl/card/full/${CARD_TYPE}_${paddedId(id)}.png"

    private fun mediaHeaders(id: Long): Headers = headers.newBuilder()
        .set("Accept", "image/avif,image/webp,image/png,image/*,*/*;q=0.8")
        .set("Referer", "$baseUrl${cardPath(id)}")
        .build()

    private fun titleOf(card: BepisCard): String {
        val custom = card.customName?.let(::cleanText)?.takeIf { it.isNotBlank() }
        if (custom != null) return custom
        val data = card.cardData
        val name = listOfNotNull(
            data?.lastName?.trim()?.takeIf { it.isNotEmpty() },
            data?.firstName?.trim()?.takeIf { it.isNotEmpty() },
        ).joinToString(" ")
        return cleanText(name).ifBlank { "Koikatsu #${card.id}" }
    }

    private fun tagNames(card: BepisCard): List<String> =
        card.tags.map { it.name.trim() }.filter { it.isNotEmpty() }.distinct()

    private fun gameTypeName(value: Int): String = when (value) {
        0 -> "Base Game"
        1 -> "Koikatsu Party (Steam)"
        2 -> "Koikatsu Party (Steam 18+ patched)"
        3 -> "Emotion Creators"
        4 -> "Koikatsu Sunshine"
        else -> "#$value"
    }

    private fun humanSize(bytes: Long): String {
        if (bytes <= 0) return "未知"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var index = 0
        while (value >= 1024 && index < units.lastIndex) {
            value /= 1024
            index += 1
        }
        return if (index == 0) {
            "$bytes B"
        } else {
            String.format(Locale.US, "%.1f %s", value, units[index])
        }
    }

    private fun cleanText(value: String?): String =
        runCatching { Jsoup.parse(value.orEmpty()).text() }.getOrDefault(value.orEmpty()).trim()

    private fun plainText(value: String?): String {
        val html = value.orEmpty()
        if (html.isBlank()) return ""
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

    private fun searchFieldOf(filters: AnimeFilterList): String {
        val state = filters.filterIsInstance<SearchFieldFilter>().firstOrNull()?.state ?: 0
        return SEARCH_FIELD_PARAMS.getOrNull(state) ?: "name"
    }

    private fun sortOf(filters: AnimeFilterList): String {
        val state = filters.filterIsInstance<SortFilter>().firstOrNull()?.state ?: 0
        return SORT_VALUES.getOrNull(state) ?: ORDER_LATEST
    }

    private class SearchFieldFilter : AnimeFilter.Select<String>("搜索字段", SEARCH_FIELD_NAMES)

    private class SortFilter : AnimeFilter.Select<String>("排序", SORT_NAMES)

    companion object {
        private const val NAME = "BepisDB"
        private const val CARD_TYPE = "KK"
        private const val PAGE_SIZE = 24
        private const val MAX_PAGES = 416
        private const val DESCRIPTION_LIMIT = 3000
        private const val FALLBACK_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val CLOUDFLARE_MESSAGE =
            "BepisDB：被 Cloudflare 拦住，请先在 Aniyomi 的 WebView 打开 " +
                "https://db.bepis.moe/koikatsu 完成验证，再回来重试。"

        private const val ORDER_LATEST = "mostRecent"
        private const val ORDER_POPULAR = "mostPopular"

        private val CARD_ID_REGEX = Regex("""/view/(\d+)""")

        private val SEARCH_FIELD_NAMES = arrayOf("角色名", "标签（英文）", "卡作者")
        private val SEARCH_FIELD_PARAMS = arrayOf("name", "tags", "cardAuthor")

        private val SORT_NAMES = arrayOf(
            "最近上传",
            "最早上传",
            "最多下载",
            "本月热门",
            "本周热门",
            "最高投票",
            "最低投票",
        )
        private val SORT_VALUES = arrayOf(
            "mostRecent",
            "leastRecent",
            "mostPopular",
            "mostPopularMonth",
            "mostPopularWeek",
            "highestVoted",
            "lowestVoted",
        )

        private val PERSONALITY_NAMES = arrayOf(
            "Sexy",
            "Ojousama",
            "Snobby",
            "Kouhai",
            "Mysterious",
            "Weirdo",
            "Yamato Nadeshiko",
            "Tomboy",
            "Pure",
            "Simple",
            "Delusional",
            "Motherly",
            "Big Sisterly",
            "Gyaru",
            "Delinquent",
            "Wild",
            "Wannabe",
            "Reluctant",
            "Jinxed",
            "Bookish",
            "Timid",
            "Typical Schoolgirl",
            "Trendy",
            "Otaku",
            "Yandere",
            "Lazy",
            "Quiet",
            "Stubborn",
            "Old-Fashioned",
            "Humble",
            "Friendly",
            "Willful",
            "Honest",
            "Glamorous",
            "Returnee",
            "Slangy",
            "Sadistic",
            "Emotionless",
            "Perfectionist",
        )
    }
}
