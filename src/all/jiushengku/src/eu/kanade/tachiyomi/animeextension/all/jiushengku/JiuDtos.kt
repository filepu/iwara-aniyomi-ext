package eu.kanade.tachiyomi.animeextension.all.jiushengku

import kotlinx.serialization.Serializable

@Serializable
internal class WpPost(
    val id: Int = 0,
    val date: String? = null,
    val modified: String? = null,
    val link: String? = null,
    val title: WpRendered? = null,
    val content: WpRendered? = null,
    val categories: List<Int> = emptyList(),
)

@Serializable
internal class WpRendered(
    val rendered: String = "",
)

@Serializable
internal class WpError(
    val code: String? = null,
    val message: String? = null,
)
