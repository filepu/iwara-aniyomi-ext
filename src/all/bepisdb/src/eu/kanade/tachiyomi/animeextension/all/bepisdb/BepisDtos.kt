package eu.kanade.tachiyomi.animeextension.all.bepisdb

import kotlinx.serialization.Serializable

@Serializable
data class BepisSearchResponse(
    val type: String = "",
    val data: BepisSearchData? = null,
    val error: String? = null,
)

@Serializable
data class BepisSearchData(
    val cards: List<BepisCard> = emptyList(),
    val searchHitCount: Int = 0,
)

@Serializable
data class BepisCardPageResponse(
    val type: String = "",
    val data: BepisCardPageData? = null,
    val error: String? = null,
)

@Serializable
data class BepisCardPageData(
    val card: BepisCard? = null,
)

@Serializable
data class BepisCard(
    val cardType: String = "KK",
    val id: Long = 0,
    val customName: String? = null,
    val dateCreatedUtc: String? = null,
    val uploader: BepisUploader? = null,
    val fileSize: Long = 0,
    val cardData: BepisCardData? = null,
    val downloadCount: Long = 0,
    val votes: Long = 0,
    val tags: List<BepisTag> = emptyList(),
    val isFeatured: Boolean = false,
    val isHidden: Boolean = false,
)

@Serializable
data class BepisUploader(
    val id: Long = 0,
    val username: String? = null,
)

@Serializable
data class BepisCardData(
    val firstName: String? = null,
    val lastName: String? = null,
    val personality: Int? = null,
    val gender: String? = null,
    val gameType: Int? = null,
    val authorHistory: List<String> = emptyList(),
    val isModded: Boolean = false,
    val bio: String? = null,
)

@Serializable
data class BepisTag(
    val name: String = "",
    val count: Int = 0,
)

@Serializable
data class BepisApiError(
    val error: String? = null,
)
