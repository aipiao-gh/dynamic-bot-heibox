package top.colter.dynamic.heibox

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import top.colter.dynamic.core.data.DynamicContent
import top.colter.dynamic.core.data.DynamicPayload
import top.colter.dynamic.core.data.ImageGridBlock
import top.colter.dynamic.core.data.ImageItem
import top.colter.dynamic.core.data.MediaKind
import top.colter.dynamic.core.data.MediaRef
import top.colter.dynamic.core.data.PlatformId
import top.colter.dynamic.core.data.PublisherInfo
import top.colter.dynamic.core.data.PublisherKey
import top.colter.dynamic.core.data.SourceEventType
import top.colter.dynamic.core.data.SourceUpdate
import top.colter.dynamic.core.data.TextBlock
import top.colter.dynamic.core.data.UpdateKey
import top.colter.dynamic.core.link.LinkKinds
import java.net.URI
import java.time.Instant
import java.util.UUID

internal val HEIBOX_PLATFORM = PlatformId.of("heibox")
internal val HEIBOX_EVENT = SourceEventType.DYNAMIC_CREATED
private val numericId = Regex("[0-9]{1,20}")
private val profilePath = Regex("/app/user/profile/([0-9]{1,20})/?")
internal val heiboxPostId = Regex("[A-Za-z0-9_-]{1,80}")
private val attachmentCachePath = Regex(
    """(?<![a-z0-9_:/])(?:file://)?(?:/storage/emulated/\d+/Android/(?:data|media)|/sdcard/Android/(?:data|media)|/data/(?:user/\d+|data))/com\.max\.xiaoheihe/[^\s"'<>]+\.(?:jpe?g|png|webp|gif|heic|bmp|mp4)(?![a-z0-9_.])""",
    RegexOption.IGNORE_CASE,
)

internal fun stripHeiboxAttachmentPaths(text: String): String = attachmentCachePath.replace(text, "")

internal data class HeiboxTopic(val id: String, val name: String, val icon: String) {
    // The host's existing publisher search only lists USER records.
    fun publisherInfo() = PublisherInfo(
        key = PublisherKey.of(HEIBOX_PLATFORM.value, externalId = "topic:$id"),
        name = name,
        avatar = MediaRef(icon, MediaKind.AVATAR),
    )
}

internal fun topicId(input: String): String? = input.trim().takeIf { it.startsWith("topic:") }
    ?.removePrefix("topic:")?.takeIf(numericId::matches)

internal fun authorId(input: String): String? {
    val value = input.trim()
    if (numericId.matches(value)) return value
    val uri = runCatching { URI(value) }.getOrNull() ?: return null
    if (uri.scheme?.lowercase() !in setOf("http", "https") ||
        uri.host?.lowercase() !in setOf("www.xiaoheihe.cn", "xiaoheihe.cn") || uri.userInfo != null
    ) return null
    return profilePath.matchEntire(uri.path.orEmpty())?.groupValues?.get(1)
}

internal fun parseAuthorProfile(result: JsonObject, userId: String): PublisherInfo {
    val account = result.obj("account_detail") ?: throw HeiboxRequestFailed("小黑盒未返回个人资料")
    val id = account.string("userid")
    if (id != userId) throw HeiboxRequestFailed("小黑盒返回的用户 ID 与查询不一致")
    return account.toAuthorInfo(userId) ?: throw HeiboxRequestFailed("小黑盒个人资料缺少昵称")
}

internal fun parseAuthorSearch(result: JsonObject): List<PublisherInfo> {
    val items = result.array("items") ?: throw HeiboxRequestFailed("小黑盒用户搜索响应缺少结果列表")
    return items.filterIsInstance<JsonObject>().mapNotNull { item ->
        if (item.string("type") != "user") return@mapNotNull null
        val info = item.obj("info") ?: return@mapNotNull null
        val id = info.string("userid")?.takeIf(numericId::matches) ?: return@mapNotNull null
        info.toAuthorInfo(id)
    }.distinctBy { it.externalId }
}

private fun JsonObject.toAuthorInfo(userId: String): PublisherInfo? {
    val name = string("username", "nickname") ?: return null
    return PublisherInfo(
        key = PublisherKey.of(HEIBOX_PLATFORM.value, externalId = userId),
        name = name,
        avatar = MediaRef(mediaUrl(string("avatar", "avartar", "avatar_url")).orEmpty(), MediaKind.AVATAR),
    )
}

internal data class HeiboxPost(
    val id: String,
    val createdAt: Long,
    val title: String?,
    val author: String?,
    val summary: String?,
    val images: List<String>,
    val pinned: Boolean,
    val shareUrl: String? = null,
) {
    fun toUpdate(publisher: PublisherInfo): SourceUpdate = SourceUpdate(
        key = UpdateKey.of(publisher.key, HEIBOX_EVENT, id),
        publisher = publisher,
        occurredAtEpochSeconds = createdAt,
        link = shareUrl?.let(::parseHeiboxLink)?.takeIf { it.kind == LinkKinds.DYNAMIC }?.normalizedUrl ?: heiboxPostUrl(id),
        payload = DynamicPayload(
            title = title,
            blocks = buildList {
                val body = listOfNotNull(author?.let { "作者 $it" }, summary).joinToString("\n")
                if (body.isNotBlank()) add(TextBlock(DynamicContent.text(body)))
                if (images.isNotEmpty()) add(ImageGridBlock(images.map { ImageItem(MediaRef(it, MediaKind.IMAGE)) }))
            },
        ),
    )
}

internal data class HeiboxPageCursor(val offset: Int = 0, val token: String = "")
internal data class HeiboxPostPage(val posts: List<HeiboxPost>, val next: HeiboxPageCursor?)

// This type deliberately does not use a data-class toString containing the credential.
internal class HeiboxSession(
    val cookies: Map<String, String> = emptyMap(),
    val userId: String = "",
    val name: String = "",
    val avatar: String = "",
    val deviceId: String = "",
    val restoredAt: Long = 0,
    val expired: Boolean = false,
) {
    fun cookieHeader(): String = cookies.entries.joinToString("; ") { (key, value) -> "$key=$value" }

    fun expiredSession(): HeiboxSession = HeiboxSession(userId = userId, name = name, expired = true)

    companion object {
        private val cookieNames = setOf("pkey", "user_pkey", "heybox_id", "user_heybox_id", "x_xhh_tokenid")

        fun fromHeader(input: String): HeiboxSession {
            require(input.length <= 32768 && input.none { it < ' ' || it == '\u007f' }) { "请粘贴单行网页 Cookie 请求头" }
            val cookies = input.trim().removePrefix("Cookie:").split(';').mapNotNull { entry ->
                val parts = entry.trim().split('=', limit = 2)
                if (parts.size != 2 || parts[0] !in cookieNames || parts[1].isBlank()) return@mapNotNull null
                parts[0] to parts[1]
            }.toMap()
            return fromCookies(cookies, UUID.randomUUID().toString().replace("-", ""))
        }

        fun fromCookies(rawCookies: Map<String, String>, deviceId: String): HeiboxSession {
            val cookies = rawCookies.filterKeys { it in cookieNames }.toMutableMap()
            val key = cookies["user_pkey"] ?: cookies["pkey"]
            require(!key.isNullOrBlank() && cookies.values.all { it.length <= 8192 && it.all(::isCookieCharacter) }) {
                "小黑盒 Cookie 缺少有效的会话凭证"
            }
            cookies["pkey"] = key
            cookies["user_pkey"] = key
            val userId = (cookies["user_heybox_id"] ?: cookies["heybox_id"]).orEmpty()
            require(userId.isEmpty() || numericId.matches(userId)) { "小黑盒账号 ID 格式无效" }
            return HeiboxSession(cookies = cookies, userId = userId, deviceId = deviceId)
        }
    }
}

private fun isCookieCharacter(character: Char): Boolean = character in '!'..'~' && character != ';'

internal fun parseRestoredSession(result: JsonObject, previous: HeiboxSession): HeiboxSession {
    val profile = result.obj("profile")
    val detail = result.obj("account_detail")
    val id = (profile?.string("heybox_id", "userid", "user_id") ?: detail?.string("userid", "heybox_id", "user_id"))
        ?.takeIf(numericId::matches)
        ?: throw HeiboxRequestFailed("小黑盒恢复响应缺少账号 ID")
    if (previous.userId.isNotBlank() && id != previous.userId) throw HeiboxRequestFailed("小黑盒会话返回了不同的账号")
    val key = result.string("pkey", "user_pkey")?.takeIf { it.length <= 8192 && it.all(::isCookieCharacter) }
        ?: throw HeiboxRequestFailed("小黑盒恢复响应缺少会话凭证")
    val cookies = previous.cookies + mapOf("pkey" to key, "user_pkey" to key, "heybox_id" to id, "user_heybox_id" to id)
    return HeiboxSession(
        cookies = cookies,
        userId = id,
        name = profile?.string("username", "nickname", "name") ?: detail?.string("username", "nickname", "name") ?: id,
        avatar = mediaUrl(profile?.string("avatar", "avatar_url") ?: detail?.string("avatar", "avatar_url", "avartar")).orEmpty(),
        deviceId = previous.deviceId,
        restoredAt = Instant.now().epochSecond,
    )
}

internal fun parseTopics(result: JsonObject): List<HeiboxTopic> {
    val categories = result.array("categories") ?: throw HeiboxRequestFailed("小黑盒板块目录格式已变化")

    fun walk(items: JsonArray): List<HeiboxTopic> = items.filterIsInstance<JsonObject>().flatMap { item ->
        val id = item.string("topic_id")?.takeIf(numericId::matches)
        val name = item.string("name", "title")
        if (id != null && name != null && item.string("valid") != "0") {
            listOf(HeiboxTopic(id, name, mediaUrl(item.string("small_pic_url", "pic_url")).orEmpty()))
        } else {
            item.array("children")?.let(::walk).orEmpty()
        }
    }

    return walk(categories).distinctBy { it.id }
}

internal fun parsePostPage(result: JsonObject, cursor: HeiboxPageCursor): HeiboxPostPage {
    val items = result.array("links", "items", "list") ?: throw HeiboxRequestFailed("小黑盒板块帖子列表格式已变化")
    val posts = items.filterIsInstance<JsonObject>().mapNotNull { parsePost(it) }
    if (items.isNotEmpty() && posts.isEmpty()) throw HeiboxRequestFailed("小黑盒列表中没有可识别的帖子")
    val noMore = result.string("has_more", "hasMore", "has_next") in setOf("0", "false") ||
        result.string("no_more", "noMore") in setOf("1", "true")
    val offset = result.string("next_offset")?.toIntOrNull() ?: (cursor.offset + items.size)
    val next = if (items.isEmpty() || noMore) null else HeiboxPageCursor(
        offset = offset,
        token = result.string("next_lastval", "lastval", "next_cursor").orEmpty(),
    )
    if (next != null && next.offset <= cursor.offset && next.token == cursor.token) throw HeiboxRequestFailed("小黑盒分页游标未推进")
    return HeiboxPostPage(posts.distinctBy { it.id }, next)
}

internal fun parseAuthorPosts(result: JsonObject, userId: String, cursor: HeiboxPageCursor): HeiboxPostPage {
    val moments = result.array("moments") ?: throw HeiboxRequestFailed("小黑盒个人动态格式已变化")
    val posts = moments.filterIsInstance<JsonObject>().mapNotNull { moment ->
        val post = moment.obj("link") ?: moment
        val owner = post.string("userid", "user_id") ?: post.obj("user", "author")?.string("userid", "user_id", "heybox_id")
        if (owner != userId) return@mapNotNull null
        parsePost(post, pinned = moment.isPinned() || post.isPinned())
    }
    val token = result.string("lastval")
    val next = if (moments.isEmpty() || token == null) null else {
        if (token == cursor.token) throw HeiboxRequestFailed("小黑盒个人动态分页游标未推进")
        HeiboxPageCursor(cursor.offset + moments.size, token)
    }
    return HeiboxPostPage(posts.distinctBy { it.id }, next)
}

private fun parsePost(item: JsonObject, pinned: Boolean = item.isPinned()): HeiboxPost? {
    val id = item.string("linkid", "link_id", "post_id")?.takeIf(heiboxPostId::matches) ?: return null
    val rawTime = item.string("create_at", "created_at", "time", "timestamp")?.toLongOrNull()
    val seconds = rawTime?.let { if (it > 99_999_999_999) it / 1000 else it }
        ?.takeIf { it in 1..(Instant.now().epochSecond + 600) }
        ?: throw HeiboxRequestFailed("小黑盒帖子缺少有效发布时间")
    val title = item.string("title")?.take(200)
    return HeiboxPost(
        id = id,
        createdAt = seconds,
        title = title,
        author = item.obj("user", "author")?.string("username", "nickname", "name")?.take(80),
        summary = item.string("description", "summary", "text", "content")
            ?.let(::stripHeiboxAttachmentPaths)?.trim()?.take(600)?.takeUnless { it.isBlank() || it == title },
        images = (item.array("imgs", "thumbs", "images", "image_urls") ?: JsonArray(emptyList()))
            .mapNotNull { image -> mediaUrl((image as? JsonObject)?.string("url", "src", "original", "image_url") ?: (image as? JsonPrimitive)?.contentOrNull) }
            .distinct().take(4),
        pinned = pinned,
        shareUrl = item.string("share_url"),
    )
}

private fun JsonObject.isPinned(): Boolean =
    string("is_top_link", "is_top", "is_pinned", "top", "pinned") in setOf("1", "true")

internal fun mediaUrl(value: String?): String? {
    val uri = value?.let { runCatching { URI(it) }.getOrNull() } ?: return null
    val host = uri.host?.lowercase() ?: return null
    return value.takeIf {
        uri.scheme.equals("https", true) && uri.userInfo == null && uri.port in setOf(-1, 443) &&
            (host.endsWith(".max-c.com") || host.endsWith(".xiaoheihe.cn"))
    }
}

internal fun JsonObject.string(vararg names: String): String? = names.firstNotNullOfOrNull {
    (get(it) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
}

internal fun JsonObject.obj(vararg names: String): JsonObject? = names.firstNotNullOfOrNull { get(it) as? JsonObject }

internal fun JsonObject.array(vararg names: String): JsonArray? = names.firstNotNullOfOrNull { get(it) as? JsonArray }
