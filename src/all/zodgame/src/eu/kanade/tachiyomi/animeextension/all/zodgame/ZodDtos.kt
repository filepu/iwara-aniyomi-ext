package eu.kanade.tachiyomi.animeextension.all.zodgame

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
internal class ApiResponse(
    @SerialName("Variables") val variables: ApiVariables? = null,
    val error: String? = null,
    @SerialName("Message") val message: ApiMessage? = null,
)

@Serializable
internal class ApiMessage(
    val messageval: String? = null,
    val messagestr: String? = null,
)

@Serializable
internal class ApiVariables(
    val readaccess: String? = null,
    val forum: ApiForum? = null,
    val forum_threadlist: List<ApiThread> = emptyList(),
    val thread: ApiThread? = null,
    val postlist: List<ApiPost> = emptyList(),
)

@Serializable
internal class ApiForum(
    val fid: String? = null,
    val name: String? = null,
    val icon: String? = null,
    val threads: String? = null,
)

@Serializable
internal class ApiThread(
    val tid: String = "",
    val fid: String? = null,
    val author: String? = null,
    val subject: String? = null,
    val dateline: String? = null,
    val lastpost: String? = null,
    val views: String? = null,
    val replies: String? = null,
    val displayorder: String? = null,
    val attachment: String? = null,
    val dbdateline: String? = null,
    val dblastpost: String? = null,
    val price: String? = null,
)

@Serializable
internal class ApiPost(
    val pid: String? = null,
    val first: String? = null,
    val author: String? = null,
    val message: String? = null,
    val dbdateline: String? = null,
    val attachments: JsonElement? = null,
)

@Serializable
internal class ApiAttachment(
    val aid: String? = null,
    val filename: String? = null,
    val filesize: String? = null,
    val attachment: String? = null,
    val url: String? = null,
    val isimage: String? = null,
    val remote: String? = null,
    val price: String? = null,
    val payed: String? = null,
    val readperm: String? = null,
    val attachsize: String? = null,
    val ext: String? = null,
)
