package eu.kanade.tachiyomi.animeextension.all.pawchive

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal class PawPost(
    val id: String = "",
    val user: String = "",
    val service: String = "",
    val title: String = "",
    val substring: String? = null,
    val content: String? = null,
    val published: String? = null,
    val added: String? = null,
    val tags: String? = null,
    @SerialName("shared_file") val sharedFile: Boolean = false,
    val file: PawFile? = null,
    val attachments: List<PawFile> = emptyList(),
    @SerialName("preview_state") val previewState: String? = null,
    @SerialName("has_full") val hasFull: Boolean? = null,
    @SerialName("detail_fetched") val detailFetched: Boolean? = null,
    val next: String? = null,
    val prev: String? = null,
)

@Serializable
internal class PawFile(
    val name: String? = null,
    val path: String? = null,
    val server: String? = null,
    @SerialName("preview_only") val previewOnly: Boolean = false,
)

@Serializable
internal class PawProfile(
    val name: String? = null,
)

@Serializable
internal class PawCreator(
    val id: String = "",
    val name: String = "",
    @SerialName("public_id") val publicId: String? = null,
    val service: String = "",
    val favorited: Int = 0,
)
