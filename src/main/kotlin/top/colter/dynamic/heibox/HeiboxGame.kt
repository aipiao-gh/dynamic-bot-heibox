package top.colter.dynamic.heibox

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import top.colter.dynamic.core.data.DynamicContent
import top.colter.dynamic.core.data.DynamicMediaCard
import top.colter.dynamic.core.data.DynamicMediaCardKind
import top.colter.dynamic.core.data.DynamicPayload
import top.colter.dynamic.core.data.MediaCardBlock
import top.colter.dynamic.core.data.MediaCardStyle
import top.colter.dynamic.core.data.MediaKind
import top.colter.dynamic.core.data.MediaRef
import top.colter.dynamic.core.data.PublisherInfo
import top.colter.dynamic.core.data.PublisherKey
import top.colter.dynamic.core.data.PublisherKind
import top.colter.dynamic.core.data.SourceUpdate
import top.colter.dynamic.core.data.TextBlock
import top.colter.dynamic.core.data.UpdateKey
import top.colter.dynamic.core.link.ParsedLink
import java.io.StringReader
import java.time.Instant
import javax.swing.text.html.HTML
import javax.swing.text.html.HTMLEditorKit
import javax.swing.text.html.parser.ParserDelegator

private const val MAX_INTRO_LENGTH = 320
private const val MAX_GAME_STATS = 6
private const val MAX_GAME_TAGS = 6
private val puaIconRegex = Regex("[\uE000-\uF8FF]")
private val whitespaceRegex = Regex("[ \\t\\x0B\\f\\r]+")
private val multiNewlineRegex = Regex("\\n{3,}")
private val consoleTypes = setOf("console", "switch", "ns", "ps", "ps4", "ps5", "psn", "xbox")
private val mobileTypes = setOf("mobile", "ios", "android")

internal fun parseLinkedGame(
    result: JsonObject,
    parsed: ParsedLink,
    gameType: String,
    appId: String,
    nowEpochSeconds: Long = Instant.now().epochSecond,
): SourceUpdate {
    val normalizedType = gameType.lowercase()
    val name = result.string("name", "game_name", "title")
        ?: throw HeiboxRequestFailed("小黑盒未返回游戏详情")
    val englishName = result.string("name_en", "short_desc")
        ?.takeUnless { it.equals(name, ignoreCase = true) }
    val canonicalId = result.string("steam_appid", "appid")?.takeIf(heiboxPostId::matches) ?: appId
    val cover = mediaUrl(result.string("image", "header_image", "share_img", "pic_url"))
        ?: result.array("screenshots")?.firstNotNullOfOrNull { item ->
            mediaUrl((item as? JsonObject)?.string("url", "image", "src") ?: (item as? JsonPrimitive)?.contentOrNull)
        }
    val icon = mediaUrl(result.string("appicon", "icon")) ?: cover.orEmpty()

    val score = result.string("score")?.takeUnless { it == "-1" || it == "0" || it == "0.0" }
    val scoreCount = extractScoreCount(result)
    val priceInfo = extractPriceInfo(result)
    val hasLowestInPrice = priceInfo?.hasLowest == true
    val stats = extractGameStats(result, skipLowestPrice = hasLowestInPrice)
    val favorRate = stats.firstOrNull { "好评率" in it.first }?.second
    val meta = extractMenuMeta(result)
    val platforms = extractPlatforms(result)
    val tags = extractGameTags(result)
    val intro = extractGameIntro(result)

    val canonicalLink = result.string("share_url")
        ?.let(::parseHeiboxLink)
        ?.takeIf { it.kind == HEIBOX_GAME_LINK_KIND }
        ?.normalizedUrl
        ?: parsed.normalizedUrl

    val badge = when {
        score != null -> "${score}分"
        priceInfo?.discount != null -> "-${priceInfo.discount}%"
        priceInfo?.isFree == true -> "免费"
        else -> platformGroupLabel(normalizedType)
    }

    val overlayInfo = buildList {
        priceInfo?.overlayText?.let(::add)
        favorRate?.let { add("好评$it") }
    }.joinToString(" · ").takeIf(String::isNotBlank)

    val cardDescription = buildList {
        val metaLine = listOfNotNull(meta.releaseDate, meta.developer, platforms.takeIf(List<String>::isNotEmpty)?.joinToString("/"))
            .joinToString(" · ")
        if (metaLine.isNotBlank()) add(metaLine)
        if (tags.isNotEmpty()) add("标签：${tags.joinToString(" · ")}")
    }.joinToString("\n")

    val bodySections = buildList {
        val ratingAndPriceLines = buildList {
            if (score != null) {
                val countPart = scoreCount?.let { "（${it}人评分）" }.orEmpty()
                add("评分：小黑盒 $score$countPart")
            }
            priceInfo?.detailLine?.let { add("价格：$it") }
        }
        if (ratingAndPriceLines.isNotEmpty()) add(ratingAndPriceLines.joinToString("\n"))

        if (stats.isNotEmpty()) {
            val statLines = stats.chunked(2).joinToString("\n") { pair ->
                pair.joinToString(" ｜ ") { (label, value) -> "$label：$value" }
            }
            add("玩家统计：\n$statLines")
        } else {
            result.string("follow_num_str")?.let { add("玩家统计：\n关注人数：$it") }
        }

        if (intro != null) add("简介：\n$intro")
    }.joinToString("\n\n")

    val publisher = PublisherInfo(
        key = PublisherKey.of(HEIBOX_PLATFORM.value, PublisherKind.OTHER, "game:$normalizedType:$canonicalId"),
        name = name,
        avatar = MediaRef(icon, MediaKind.AVATAR),
    )

    val card = MediaCardBlock(
        style = if (cover != null) MediaCardStyle.LARGE else MediaCardStyle.SMALL,
        card = DynamicMediaCard(
            kind = DynamicMediaCardKind.PRODUCT,
            sourceKind = "heibox.game.$normalizedType",
            id = canonicalId,
            title = if (englishName != null) "$name / $englishName" else name,
            description = cardDescription,
            badge = badge,
            cover = cover?.let { MediaRef(it, MediaKind.COVER) },
            info = overlayInfo,
            link = canonicalLink,
        ),
    )

    val blocks = buildList {
        add(card)
        if (bodySections.isNotBlank()) add(TextBlock(DynamicContent.text(bodySections)))
    }

    val templateFields = buildMap {
        put("title", name)
        englishName?.let { put("englishName", it) }
        score?.let { put("score", it) }
        scoreCount?.let { put("scoreCount", it) }
        if (priceInfo?.isFree == true) {
            put("price", "免费")
        } else {
            priceInfo?.currentPrice?.let { put("price", "￥$it") }
            priceInfo?.originalPrice?.takeIf { it != priceInfo.currentPrice }?.let { put("originalPrice", "￥$it") }
            priceInfo?.discount?.let { put("discount", "-$it%") }
            priceInfo?.lowestTag?.let { put("lowestPrice", it) }
        }
        priceInfo?.detailLine?.let { put("priceDetail", it) }
        favorRate?.let { put("favorRate", it) }
        meta.releaseDate?.let { put("releaseDate", it) }
        meta.developer?.let { put("developer", it) }
        meta.publisher?.let { put("publisher", it) }
        platforms.takeIf(List<String>::isNotEmpty)?.let { put("platforms", it.joinToString(" / ")) }
        tags.takeIf(List<String>::isNotEmpty)?.let { put("tags", it.joinToString(" · ")) }
        intro?.let { put("intro", it) }
    }

    return SourceUpdate(
        key = UpdateKey.of(publisher.key, HEIBOX_EVENT, "$normalizedType:$canonicalId"),
        publisher = publisher,
        occurredAtEpochSeconds = nowEpochSeconds,
        link = canonicalLink,
        payload = DynamicPayload(blocks = blocks),
    ).withTemplate(
        templateType = HEIBOX_GAME_LINK_KIND,
        templateFields = templateFields,
    )
}

private data class GamePriceInfo(
    val isFree: Boolean,
    val currentPrice: String? = null,
    val originalPrice: String? = null,
    val discount: Int?,
    val hasLowest: Boolean,
    val lowestTag: String? = null,
    val overlayText: String?,
    val detailLine: String?,
)

private data class GameMenuMeta(
    val releaseDate: String? = null,
    val developer: String? = null,
    val publisher: String? = null,
)

private fun extractScoreCount(result: JsonObject): String? {
    result.obj("comment_stats")?.string("score_comment")?.let { return it }
    val scoreItems = result.array("comment_scores")?.filterIsInstance<JsonObject>().orEmpty()
    val preferred = scoreItems.firstOrNull { it.string("score_type_name") == "全部" } ?: scoreItems.firstOrNull()
    return preferred?.obj("comment_stats")?.string("score_comment")
}

private fun extractPriceInfo(result: JsonObject): GamePriceInfo? {
    val isFree = result.string("is_free") in setOf("1", "true")
    val price = result.obj("price")
    if (price == null) {
        return if (isFree) {
            GamePriceInfo(
                isFree = true,
                discount = null,
                hasLowest = false,
                overlayText = "免费游玩",
                detailLine = "免费游玩",
            )
        } else null
    }
    val current = price.string("current")
    val initial = price.string("initial")
    val discount = price.string("discount")?.toIntOrNull()?.takeIf { it > 0 }
    val lowest = price.string("lowest_price")
    val isNewLowest = price.string("new_lowest") in setOf("1", "true")
    val isLowest = price.string("is_lowest") in setOf("1", "true")
    val deadline = price.string("deadline_date") ?: result.string("deadline_desc")
    val couponFinal = result.obj("heybox_price")?.obj("coupon_info")?.string("final_price")
        ?.takeIf { it != current }

    val lowestTag = when {
        isNewLowest -> "新史低"
        isLowest -> "平史低"
        lowest != null -> "史低￥$lowest"
        else -> null
    }

    if (isFree && (current == null || current == "0" || current == "0.0")) {
        return GamePriceInfo(
            isFree = true,
            discount = null,
            hasLowest = false,
            overlayText = "免费游玩",
            detailLine = "免费游玩",
        )
    }

    val overlay = buildString {
        if (current != null) append("￥$current")
        val extras = listOfNotNull(discount?.let { "-$it%" }, lowestTag)
        if (extras.isNotEmpty()) {
            if (isNotEmpty()) append(' ')
            append("(${extras.joinToString(" · ")})")
        }
    }.takeIf(String::isNotBlank)

    val detail = buildString {
        if (current != null) append("￥$current")
        if (initial != null && initial != current) {
            append("（原价 ￥$initial")
            discount?.let { append("，-$it%") }
            append('）')
        } else if (discount != null) {
            append("（-$discount%）")
        }
        val notes = listOfNotNull(
            lowestTag,
            deadline,
            couponFinal?.let { "黑盒券后 ￥$it" },
        )
        if (notes.isNotEmpty()) {
            if (isNotEmpty()) append(" · ")
            append(notes.joinToString(" · "))
        }
    }.takeIf(String::isNotBlank)

    return GamePriceInfo(
        isFree = false,
        currentPrice = current,
        originalPrice = initial,
        discount = discount,
        hasLowest = lowestTag != null,
        lowestTag = lowestTag,
        overlayText = overlay,
        detailLine = detail,
    )
}

private fun extractGameStats(result: JsonObject, skipLowestPrice: Boolean): List<Pair<String, String>> {
    val gameData = result.obj("user_num")?.array("game_data") ?: return emptyList()
    return gameData.filterIsInstance<JsonObject>().mapNotNull { item ->
        val label = item.string("desc")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        if ("趋势" in label) return@mapNotNull null
        if (skipLowestPrice && label == "史低价格") return@mapNotNull null
        val value = extractRichTextValue(item.obj("hb_rich_text")) ?: item.string("value")
        val cleaned = value?.trim()?.takeIf { it.isNotEmpty() && it != "-" } ?: return@mapNotNull null
        label to cleaned
    }.take(MAX_GAME_STATS)
}

private fun extractRichTextValue(richText: JsonObject?): String? {
    val attrs = richText?.array("attrs") ?: return null
    val text = buildString {
        attrs.filterIsInstance<JsonObject>().forEach { attr ->
            if (attr.string("type") == "text") {
                attr.string("text")?.let(::append)
            }
        }
    }.trim()
    return text.takeIf(String::isNotEmpty)
}

private fun extractMenuMeta(result: JsonObject): GameMenuMeta {
    var releaseDate: String? = null
    var developer: String? = null
    var publisher: String? = null
    result.array("menu_v2")?.filterIsInstance<JsonObject>()?.forEach { item ->
        val value = item.string("value") ?: return@forEach
        when (item.string("type")) {
            "release_date" -> if (releaseDate == null) releaseDate = value
            "developer" -> if (developer == null) developer = value
            "publisher" -> if (publisher == null) publisher = value
        }
    }
    return GameMenuMeta(releaseDate = releaseDate, developer = developer, publisher = publisher)
}

private fun extractPlatforms(result: JsonObject): List<String> {
    val raw = result.array("platforms")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
        ?.filter(String::isNotEmpty)
        ?: result.array("platforms_list")?.mapNotNull { (it as? JsonObject)?.string("platf") }
        .orEmpty()
    return raw.map(::formatPlatformName).distinct()
}

private fun formatPlatformName(raw: String): String = when (raw.lowercase()) {
    "steam" -> "Steam"
    "epic" -> "Epic"
    "pc" -> "PC"
    "ps", "psn" -> "PS"
    "ps4" -> "PS4"
    "ps5" -> "PS5"
    "xbox" -> "Xbox"
    "switch", "ns" -> "Switch"
    "ios" -> "iOS"
    "android" -> "Android"
    else -> raw
}

private fun platformGroupLabel(gameType: String): String = when (gameType.lowercase()) {
    in consoleTypes -> "主机游戏"
    in mobileTypes -> "手游"
    else -> "PC游戏"
}

private fun extractGameTags(result: JsonObject): List<String> {
    val tags = linkedSetOf<String>()
    result.array("common_tags")?.filterIsInstance<JsonObject>()?.forEach { entry ->
        when (entry.string("type")) {
            "steam_aggre" -> entry.array("desc_list")?.forEach { elem ->
                cleanTag((elem as? JsonPrimitive)?.contentOrNull)?.let(tags::add)
            }
            "simple_tag" -> cleanTag(entry.string("desc"))?.let(tags::add)
        }
    }
    return tags.take(MAX_GAME_TAGS)
}

private fun cleanTag(raw: String?): String? = raw
    ?.let { puaIconRegex.replace(it, "") }
    ?.replace(whitespaceRegex, " ")
    ?.trim()
    ?.takeIf(String::isNotEmpty)

private fun extractGameIntro(result: JsonObject): String? {
    val raw = result.string("about_the_game", "description", "short_description", "intro") ?: return null
    val plain = if ('<' in raw && '>' in raw) stripHtml(raw) else raw
    val normalized = plain
        .replace('\u00A0', ' ')
        .split('\n')
        .joinToString("\n") { it.replace(whitespaceRegex, " ").trim() }
        .replace(multiNewlineRegex, "\n\n")
        .trim()
    if (normalized.isEmpty()) return null
    return if (normalized.length > MAX_INTRO_LENGTH) {
        normalized.take(MAX_INTRO_LENGTH).trimEnd() + "..."
    } else {
        normalized
    }
}

private fun stripHtml(html: String): String {
    val buffer = StringBuilder()
    ParserDelegator().parse(StringReader(html.take(50_000)), object : HTMLEditorKit.ParserCallback() {
        override fun handleText(data: CharArray, pos: Int) {
            buffer.append(data)
        }

        override fun handleEndTag(tag: HTML.Tag, pos: Int) {
            if (tag.isBlock) buffer.append('\n')
        }

        override fun handleSimpleTag(tag: HTML.Tag, attributes: javax.swing.text.MutableAttributeSet, pos: Int) {
            if (tag == HTML.Tag.BR) buffer.append('\n')
        }
    }, true)
    return buffer.toString()
}
