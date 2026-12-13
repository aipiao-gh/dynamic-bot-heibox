package top.colter.dynamic.heibox

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import top.colter.dynamic.core.data.DynamicContent
import top.colter.dynamic.core.data.DynamicPayload
import top.colter.dynamic.core.data.ImageGridBlock
import top.colter.dynamic.core.data.ImageItem
import top.colter.dynamic.core.data.MediaKind
import top.colter.dynamic.core.data.MediaRef
import top.colter.dynamic.core.data.PublisherInfo
import top.colter.dynamic.core.data.PublisherKey
import top.colter.dynamic.core.data.SourceUpdate
import top.colter.dynamic.core.data.TextBlock
import top.colter.dynamic.core.data.UpdateKey
import top.colter.dynamic.core.link.LinkKinds
import top.colter.dynamic.core.link.LinkPreview
import top.colter.dynamic.core.link.LinkResolution
import top.colter.dynamic.core.link.ParsedLink
import java.io.StringReader
import java.net.URI
import java.net.URLDecoder
import javax.swing.text.MutableAttributeSet
import javax.swing.text.html.HTML
import javax.swing.text.html.HTMLEditorKit
import javax.swing.text.html.parser.ParserDelegator

private val embeddedHttpUrl = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)
private val webPostPath = Regex("/app/(?:bbs|topic)/link/([A-Za-z0-9_-]{1,80})/?")
private const val APP_SHARE_PATH = "/v3/bbs/app/api/web/share"
private const val MAX_BODY_LENGTH = 1800
private const val MAX_IMAGES = 6

internal fun heiboxPostUrl(id: String): String = "https://www.xiaoheihe.cn/app/bbs/link/$id"

internal fun parseHeiboxLink(input: String): ParsedLink? {
    // The test console can receive the full App share text. The chat pipeline passes a URL.
    return embeddedHttpUrl.findAll(input.trim()).firstNotNullOfOrNull { candidate ->
        val url = candidate.value.trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '}', '。', '，', '；', '：', '！', '？', '）', '】', '》')
        val uri = runCatching { URI(url.replace("&amp;", "&")) }.getOrNull() ?: return@firstNotNullOfOrNull null
        val host = uri.host?.lowercase() ?: return@firstNotNullOfOrNull null
        val defaultPort = if (uri.scheme.equals("https", true)) 443 else 80
        if (uri.userInfo != null || uri.port != -1 && uri.port != defaultPort) {
            return@firstNotNullOfOrNull null
        }
        authorId(url)?.let { id ->
            return@firstNotNullOfOrNull ParsedLink(HEIBOX_PLATFORM, LinkKinds.USER, id,
                "https://www.xiaoheihe.cn/app/user/profile/$id", url)
        }
        val path = uri.path.orEmpty().trimEnd('/')
        val id = when (host) {
            "xiaoheihe.cn", "www.xiaoheihe.cn" -> {
                webPostPath.matchEntire(path)?.groupValues?.get(1)
                    ?: if (path == "/bbs/post_share") uri.postId() else null
            }
            "api.xiaoheihe.cn" -> if (path == APP_SHARE_PATH) uri.postId() else null
            else -> null
        } ?: return@firstNotNullOfOrNull null
        ParsedLink(HEIBOX_PLATFORM, LinkKinds.DYNAMIC, id, heiboxPostUrl(id), url)
    }
}

private fun URI.postId(): String? = rawQuery.orEmpty().split('&')
    .filter { it.startsWith("link_id=") }.singleOrNull()?.substringAfter('=')
    ?.let { URLDecoder.decode(it, Charsets.UTF_8) }?.takeIf(heiboxPostId::matches)

internal suspend fun resolveHeiboxLink(api: HeiboxApi, link: ParsedLink, session: HeiboxSession?, emojis: HeiboxEmojis): LinkResolution = try {
    when {
        link.platformId != HEIBOX_PLATFORM -> LinkResolution.Failed(link, "无法解析其他平台的链接")
        link.kind == LinkKinds.USER -> {
            val author = authorId(link.targetId)?.let { api.authorProfile(it, session) }
            if (author == null) LinkResolution.Failed(link, "小黑盒作者不存在或主页不可访问")
            else LinkResolution.Preview(link, LinkPreview(
                platformId = HEIBOX_PLATFORM,
                kind = LinkKinds.USER,
                id = author.externalId,
                url = link.normalizedUrl,
                title = author.name,
                description = "小黑盒用户主页",
                cover = author.avatar.takeIf { it.uri.isNotBlank() },
                publisher = author,
            ))
        }
        link.kind == LinkKinds.DYNAMIC && heiboxPostId.matches(link.targetId) -> {
            val update = parseLinkedPost(api.postDetail(link.targetId, session), link)
            LinkResolution.Dynamic(link, emojis.apply(update))
        }
        else -> LinkResolution.Failed(link, "无法识别这条小黑盒链接")
    }
} catch (_: HeiboxLoginRequired) {
    LinkResolution.Failed(link, "小黑盒要求登录后查看内容，请在账号连接页登录")
} catch (error: HeiboxRequestFailed) {
    LinkResolution.Failed(link, error.message.orEmpty())
}

internal fun parseLinkedPost(result: JsonObject, parsed: ParsedLink): SourceUpdate {
    val detail = result.obj("link") ?: throw HeiboxRequestFailed("小黑盒未返回帖子，可能已删除或设为不可见")
    val body = detail.obj("body") ?: detail
    val postId = body.string("link_id", "linkid")?.takeIf(heiboxPostId::matches)
        ?: throw HeiboxRequestFailed("小黑盒帖子详情缺少帖子 ID")
    val user = body.obj("user", "author")
    val userId = authorId(user?.string("userid", "heybox_id", "user_id") ?: body.string("userid").orEmpty())
        ?: throw HeiboxRequestFailed("小黑盒帖子详情缺少作者 ID")
    val publisher = PublisherInfo(
        key = PublisherKey.of(HEIBOX_PLATFORM.value, externalId = userId),
        name = user?.string("username", "nickname") ?: userId,
        avatar = MediaRef(mediaUrl(user?.string("avatar", "avartar")).orEmpty(), MediaKind.AVATAR),
    )
    val content = HeiboxPreviewContent()
    content.add(body["text"] ?: body["content"])
    if (content.text().isBlank()) content.add(body["description"])
    val title = body.string("title")?.let { HeiboxPreviewContent().apply { addText(it) }.text().take(200) }
    val images = (content.images + listOf("imgs", "thumbs", "images").flatMap { key ->
        (body[key] as? JsonArray)?.mapNotNull { image -> extractHeiboxImage(image) }.orEmpty()
    }).distinct().take(MAX_IMAGES)
    val text = content.text()
    val blocks = buildList {
        if (text.isNotBlank() && text != title) add(TextBlock(DynamicContent.text(text)))
        if (images.isNotEmpty()) add(ImageGridBlock(images.map { ImageItem(MediaRef(it, MediaKind.IMAGE)) }))
    }
    if (title.isNullOrBlank() && blocks.isEmpty()) throw HeiboxRequestFailed("小黑盒未返回可预览的帖子内容")
    val share = detail.obj("share_info")?.string("share_url", "url") ?: body.string("share_url")
    val link = share?.let(::parseHeiboxLink)?.takeIf { it.kind == LinkKinds.DYNAMIC }?.normalizedUrl ?: parsed.normalizedUrl
    return SourceUpdate(
        key = UpdateKey.of(publisher.key, HEIBOX_EVENT, postId),
        publisher = publisher,
        occurredAtEpochSeconds = body.string("create_time", "create_at")?.toLongOrNull()?.coerceAtLeast(0) ?: 0,
        link = link,
        payload = DynamicPayload(title = title, blocks = blocks),
    )
}

private fun extractHeiboxImage(node: JsonElement): String? = mediaUrl(when (node) {
    is JsonObject -> node.string("url", "src", "original", "image_url")
    is JsonPrimitive -> node.contentOrNull
    else -> null
})

private class HeiboxPreviewContent {
    private val buffer = StringBuilder()
    val images = linkedSetOf<String>()

    fun text(): String = buffer.toString().trim().replace(Regex("\\n{3,}"), "\n\n")

    fun add(node: JsonElement?) {
        when (node) {
            is JsonArray -> node.take(100).forEach { item ->
                if (item is JsonObject) {
                    val isMediaItem = item.string("type")?.lowercase() in setOf("img", "image", "video")
                    if (!isMediaItem) {
                        item.string("text", "html")?.let {
                            val before = buffer.length
                            addText(it)
                            if (buffer.length > before) append("\n")
                        }
                    }
                    if (images.size < MAX_IMAGES) extractHeiboxImage(item)?.let(images::add)
                } else if (item is JsonPrimitive) item.contentOrNull?.let(::addText)
            }
            is JsonPrimitive -> {
                val value = node.contentOrNull ?: return
                val list = if (value.trimStart().startsWith("[")) runCatching { Json.parseToJsonElement(value) as? JsonArray }.getOrNull() else null
                if (list != null) add(list) else addText(value)
            }
            else -> Unit
        }
    }

    fun addText(value: String) {
        if ('<' !in value) {
            append(value)
            return
        }
        ParserDelegator().parse(StringReader(value.take(100_000)), object : HTMLEditorKit.ParserCallback() {
            private var emojiSpanDepth = 0

            override fun handleStartTag(tag: HTML.Tag, attributes: MutableAttributeSet, pos: Int) {
                if (tag != HTML.Tag.SPAN) return
                if (emojiSpanDepth > 0) {
                    emojiSpanDepth++
                } else if (appendEmoji(attributes)) {
                    emojiSpanDepth = 1
                }
            }

            override fun handleText(data: CharArray, pos: Int) {
                if (emojiSpanDepth == 0) append(String(data))
            }

            override fun handleEndTag(tag: HTML.Tag, pos: Int) {
                if (tag == HTML.Tag.SPAN && emojiSpanDepth > 0) emojiSpanDepth--
                if (tag.isBlock) append("\n")
            }

            override fun handleSimpleTag(tag: HTML.Tag, attributes: MutableAttributeSet, pos: Int) {
                if (tag == HTML.Tag.BR) append("\n")
                if (tag != HTML.Tag.IMG || emojiSpanDepth > 0 || appendEmoji(attributes) || images.size >= MAX_IMAGES) return
                val url = attributes.getAttribute("data-original") ?: attributes.getAttribute(HTML.Attribute.SRC)
                mediaUrl(url?.toString())?.let(images::add)
            }

            private fun appendEmoji(attributes: MutableAttributeSet): Boolean {
                val code = heiboxHtmlEmoji(
                    attributes.getAttribute("data-emoji")?.toString(),
                    attributes.getAttribute(HTML.Attribute.CLASS)?.toString(),
                ) ?: return false
                append("[$code]")
                return true
            }
        }, true)
    }

    private fun append(value: String) {
        buffer.append(stripHeiboxAttachmentPaths(value).take(MAX_BODY_LENGTH - buffer.length))
    }
}
