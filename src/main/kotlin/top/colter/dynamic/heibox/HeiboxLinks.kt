package top.colter.dynamic.heibox

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import top.colter.dynamic.core.data.DynamicBlock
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
private val webGamePath = Regex("/app/topic/game/([A-Za-z0-9_-]{1,20})/([A-Za-z0-9_-]{1,80})/?")
private val gameTypePattern = Regex("[A-Za-z0-9_-]{1,20}")
internal const val HEIBOX_GAME_LINK_KIND = "game"
private const val APP_SHARE_PATH = "/v3/bbs/app/api/web/share"
private const val GAME_SHARE_PATH = "/game/share_game_detail"
private const val MAX_BODY_LENGTH = 1800
private const val MAX_IMAGES = 6
private const val MAX_ARTICLE_IMAGES = 9
private const val ARTICLE_LINK_STYLE = "101"

internal fun heiboxPostUrl(id: String): String = "https://www.xiaoheihe.cn/app/bbs/link/$id"

internal fun heiboxGameUrl(gameType: String, appId: String): String =
    "https://www.xiaoheihe.cn/app/topic/game/$gameType/$appId"

internal fun parseHeiboxGameTarget(targetId: String): Pair<String, String>? {
    val parts = targetId.split(':', limit = 2)
    if (parts.size != 2) return null
    val gameType = parts[0].lowercase().takeIf(gameTypePattern::matches) ?: return null
    val appId = parts[1].takeIf(heiboxPostId::matches) ?: return null
    return gameType to appId
}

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
        when (host) {
            "xiaoheihe.cn", "www.xiaoheihe.cn" -> {
                webGamePath.matchEntire(path)?.let { match ->
                    val gameType = match.groupValues[1].lowercase()
                    val appId = match.groupValues[2]
                    return@firstNotNullOfOrNull ParsedLink(
                        HEIBOX_PLATFORM, HEIBOX_GAME_LINK_KIND, "$gameType:$appId", heiboxGameUrl(gameType, appId), url,
                    )
                }
                if (path == GAME_SHARE_PATH) {
                    return@firstNotNullOfOrNull uri.gameLink(url)
                }
            }
            "api.xiaoheihe.cn" -> if (path == GAME_SHARE_PATH) {
                return@firstNotNullOfOrNull uri.gameLink(url)
            }
        }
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

private fun URI.gameLink(rawUrl: String): ParsedLink? {
    val appId = singleQueryParam("appid", "steam_appid")?.takeIf(heiboxPostId::matches) ?: return null
    val rawType = singleQueryParam("game_type")
    if (rawType == null && hasQueryParam("game_type")) return null
    val gameType = (rawType ?: "pc").lowercase().takeIf(gameTypePattern::matches) ?: return null
    return ParsedLink(HEIBOX_PLATFORM, HEIBOX_GAME_LINK_KIND, "$gameType:$appId", heiboxGameUrl(gameType, appId), rawUrl)
}

private fun URI.hasQueryParam(name: String): Boolean =
    rawQuery.orEmpty().split('&').any { it.startsWith("$name=") }

private fun URI.singleQueryParam(vararg names: String): String? {
    val pairs = rawQuery.orEmpty().split('&').filter(String::isNotEmpty)
    for (name in names) {
        val matches = pairs.filter { it.startsWith("$name=") }
        if (matches.isEmpty()) continue
        if (matches.size != 1) return null
        return runCatching { URLDecoder.decode(matches[0].substringAfter('='), Charsets.UTF_8) }.getOrNull()
    }
    return null
}

private fun URI.postId(): String? = singleQueryParam("link_id")?.takeIf(heiboxPostId::matches)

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
        link.kind == HEIBOX_GAME_LINK_KIND -> {
            val (gameType, appId) = parseHeiboxGameTarget(link.targetId)
                ?: return LinkResolution.Failed(link, "无法识别这条小黑盒游戏链接")
            val update = parseLinkedGame(api.gameDetail(gameType, appId, session), link, gameType, appId)
            val applied = emojis.apply(update)
            LinkResolution.Dynamic(
                parsedLink = link,
                update = applied,
            ).withTemplate(
                templateType = HEIBOX_GAME_LINK_KIND,
                templateFields = applied.templateFields,
            )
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
    val payload = parseHeiboxDetailPayload(body)
        ?: throw HeiboxRequestFailed("小黑盒未返回可预览的帖子内容")
    val share = detail.obj("share_info")?.string("share_url", "url") ?: body.string("share_url")
    val link = share?.let(::parseHeiboxLink)?.takeIf { it.kind == LinkKinds.DYNAMIC }?.normalizedUrl ?: parsed.normalizedUrl
    return SourceUpdate(
        key = UpdateKey.of(publisher.key, HEIBOX_EVENT, postId),
        publisher = publisher,
        occurredAtEpochSeconds = body.string("create_time", "create_at")?.toLongOrNull()?.coerceAtLeast(0) ?: 0,
        link = link,
        payload = payload,
    )
}

internal fun isHeiboxArticle(body: JsonObject): Boolean {
    if (body.string("link_style") == ARTICLE_LINK_STYLE) return true
    return body["text"]?.let(::parseHeiboxContentArray)?.any { item ->
        (item as? JsonObject)?.string("type")?.equals("html", ignoreCase = true) == true
    } == true
}

internal fun parseArticlePayloadFromDetail(result: JsonObject, authorPrefix: String? = null): DynamicPayload? {
    val detail = result.obj("link") ?: return null
    val body = detail.obj("body") ?: detail
    if (!isHeiboxArticle(body)) return null
    return parseHeiboxDetailPayload(body, authorPrefix = authorPrefix)
}

private fun parseHeiboxDetailPayload(body: JsonObject, authorPrefix: String? = null): DynamicPayload? {
    val article = isHeiboxArticle(body)
    val content = HeiboxPreviewContent(
        preserveOrder = article,
        maxImages = if (article) MAX_ARTICLE_IMAGES else MAX_IMAGES,
    )
    content.add(body["text"] ?: body["content"])
    if (!content.hasText()) content.add(body["description"])
    val title = body.string("title")?.let {
        HeiboxPreviewContent(preserveOrder = false, maxImages = 0).apply { addText(it) }.plainText().take(200)
    }
    val fallbackImages = listOf("imgs", "thumbs", "images").flatMap { key ->
        (body[key] as? JsonArray)?.mapNotNull { image -> extractHeiboxImage(image) }.orEmpty()
    }
    val blocks = content.buildBlocks(title = title, fallbackImages = fallbackImages, authorPrefix = authorPrefix)
    if (title.isNullOrBlank() && blocks.isEmpty()) return null
    return DynamicPayload(title = title, blocks = blocks)
}

private fun parseHeiboxContentArray(node: JsonElement): JsonArray? = when (node) {
    is JsonArray -> node
    is JsonPrimitive -> node.contentOrNull?.takeIf { it.trimStart().startsWith("[") }?.let {
        runCatching { Json.parseToJsonElement(it) as? JsonArray }.getOrNull()
    }
    else -> null
}

private fun extractHeiboxImage(node: JsonElement): String? = mediaUrl(when (node) {
    is JsonObject -> node.string("url", "src", "original", "image_url")
    is JsonPrimitive -> node.contentOrNull
    else -> null
})

private class HeiboxPreviewContent(
    private val preserveOrder: Boolean,
    private val maxImages: Int,
) {
    private val blocks = mutableListOf<DynamicBlock>()
    private val buffer = StringBuilder()
    private var totalTextLength = 0
    private var truncated = false
    val images = linkedSetOf<String>()

    fun plainText(): String = normalizeText(buffer.toString())

    fun hasText(): Boolean = blocks.any { it is TextBlock } || buffer.isNotBlank()

    fun add(node: JsonElement?) {
        if (truncated && preserveOrder) return
        when (node) {
            is JsonArray -> node.take(100).forEach { item ->
                if (truncated && preserveOrder) return@forEach
                if (item is JsonObject) {
                    val isMediaItem = item.string("type")?.lowercase() in setOf("img", "image", "video")
                    if (!isMediaItem) {
                        item.string("text", "html")?.let {
                            val before = buffer.length
                            addText(it)
                            if (buffer.length > before) append("\n")
                        }
                    }
                    extractHeiboxImage(item)?.let(::addImage)
                } else if (item is JsonPrimitive) item.contentOrNull?.let(::addText)
            }
            is JsonPrimitive -> {
                val value = node.contentOrNull ?: return
                val list = parseHeiboxContentArray(node)
                if (list != null) add(list) else addText(value)
            }
            else -> Unit
        }
    }

    fun addText(value: String) {
        if (truncated) return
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
                if (tag != HTML.Tag.IMG || emojiSpanDepth > 0 || appendEmoji(attributes)) return
                val url = attributes.getAttribute("data-original") ?: attributes.getAttribute(HTML.Attribute.SRC)
                mediaUrl(url?.toString())?.let(::addImage)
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

    fun buildBlocks(title: String?, fallbackImages: List<String>, authorPrefix: String? = null): List<DynamicBlock> {
        if (!preserveOrder) {
            val text = normalizeText(buffer.toString())
            val allImages = (images + fallbackImages).distinct().take(maxImages)
            return buildList {
                val body = listOfNotNull(authorPrefix, text.takeIf { it.isNotBlank() && it != title }).joinToString("\n")
                if (body.isNotBlank()) add(TextBlock(DynamicContent.text(body)))
                if (allImages.isNotEmpty()) add(ImageGridBlock(allImages.map { ImageItem(MediaRef(it, MediaKind.IMAGE)) }))
            }
        }
        flushText()
        if (truncated) {
            val lastTextIndex = blocks.indexOfLast { it is TextBlock }
            if (lastTextIndex >= 0) {
                val last = blocks[lastTextIndex] as TextBlock
                val text = last.content.plainText
                if (!text.endsWith("...") && !text.endsWith("…")) {
                    blocks[lastTextIndex] = TextBlock(DynamicContent.text("$text..."))
                }
            }
        }
        val textBlocks = blocks.filterIsInstance<TextBlock>()
        if (textBlocks.size == 1 && textBlocks.single().content.plainText == title) {
            blocks.removeAll { it is TextBlock }
        }
        if (authorPrefix != null) {
            val firstTextIndex = blocks.indexOfFirst { it is TextBlock }
            if (firstTextIndex == 0) {
                val first = blocks[0] as TextBlock
                blocks[0] = TextBlock(DynamicContent.text("$authorPrefix\n${first.content.plainText}"))
            } else {
                blocks.add(0, TextBlock(DynamicContent.text(authorPrefix)))
            }
        }
        if (images.isEmpty()) {
            val extraImages = fallbackImages.distinct().take(maxImages)
            if (extraImages.isNotEmpty()) {
                blocks.add(ImageGridBlock(extraImages.map { ImageItem(MediaRef(it, MediaKind.IMAGE)) }))
            }
        }
        return blocks.toList()
    }

    private fun addImage(url: String) {
        if ((truncated && preserveOrder) || images.size >= maxImages || !images.add(url)) return
        if (preserveOrder) {
            flushText()
            blocks.add(ImageGridBlock(listOf(ImageItem(MediaRef(url, MediaKind.IMAGE)))))
        }
    }

    private fun flushText() {
        val text = normalizeText(buffer.toString())
        buffer.clear()
        if (text.isNotEmpty()) blocks.add(TextBlock(DynamicContent.text(text)))
    }

    private fun append(value: String) {
        if (truncated) return
        val cleaned = stripHeiboxAttachmentPaths(value)
        if (cleaned.isEmpty()) return
        val remaining = MAX_BODY_LENGTH - totalTextLength
        if (remaining <= 0) {
            if (cleaned.isNotBlank()) truncated = true
            return
        }
        if (cleaned.length > remaining) {
            buffer.append(cleaned, 0, remaining)
            totalTextLength += remaining
            if (cleaned.substring(remaining).isNotBlank()) truncated = true
        } else {
            buffer.append(cleaned)
            totalTextLength += cleaned.length
        }
    }

    private fun normalizeText(value: String): String = value.trim().replace(Regex("\\n{3,}"), "\n\n")
}
