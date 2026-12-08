package top.colter.dynamic.heibox

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat

private const val SITE_ASSETS = "https://static.max-c.com/static/heybox/webapp/@heybox-spa/website/app/"
private val bundleUrl = Regex("""${Regex.escape(SITE_ASSETS)}index-(?!legacy-)[A-Za-z0-9_-]+\.(js|css)(?=["'])""")
private val namesPattern = Regex("""\{name:\s*("(?:[^"\\]|\\.)*"),\s*id:\s*"([0-9]{1,8})"""")
private val spriteSource = Regex("""background-image:\s*url\(["']?([^\s)"']+)["']?\)""")
private val pngSignature = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
private val families = listOf("cube", "heygirl")

internal data class HeiboxEmojiRelease(
    val revision: String,
    val groups: JsonObject,
    val sheets: Map<String, ByteArray>,
)

internal class HeiboxEmojiSync(
    private val fetch: suspend (URI, Int) -> ByteArray = ::downloadEmojiAsset,
) {
    suspend fun download(previousRevision: String?): HeiboxEmojiRelease? {
        val html = read(URI.create(HEIBOX_HOME), 512_000)
        val urls = bundleUrl.findAll(html).associate { it.groupValues[1] to it.value }
        val scriptUrl = urls["js"] ?: failEmojiSync("官网入口缺少脚本")
        val cssUrl = urls["css"] ?: failEmojiSync("官网入口缺少样式表")
        val revision = sha256("$scriptUrl\n$cssUrl".encodeToByteArray())
        if (revision == previousRevision) return null

        val script = read(URI.create(scriptUrl), 6_000_000)
        val css = read(URI.create(cssUrl), 2_000_000)
        val sheets = linkedMapOf<String, ByteArray>()
        val groups = linkedMapOf<String, JsonObject>()
        for (family in families) {
            val group = parseEmojiGroup(script, css, family)
            val png = fetch(group.url, 4_000_000)
            validateEmojiSheet(png, group.columns, group.rows)
            val layout = "${group.columns}x${group.rows}\n${group.items}".encodeToByteArray()
            val sheet = "web-${sha256(png + layout)}"
            sheets[sheet] = png
            groups[family] = buildJsonObject {
                put("sprite", sheet)
                put("columns", group.columns)
                put("rows", group.rows)
                put("items", group.items)
            }
        }
        return HeiboxEmojiRelease(revision, JsonObject(groups), sheets)
    }

    private suspend fun read(uri: URI, limit: Int): String = fetch(uri, limit).decodeToString()
}

private data class EmojiGroup(val url: URI, val columns: Int, val rows: Int, val items: JsonObject)

private fun parseEmojiGroup(script: String, css: String, family: String): EmojiGroup {
    val symbol = Regex("""\btype:\s*"$family",\s*list:\s*([\w$]+)\s*}""")
        .find(script)?.groupValues?.get(1) ?: failEmojiSync("找不到 $family 表情分组")
    val list = Regex("""(?<![\w$])${Regex.escape(symbol)}\s*=\s*\[(\{name:[^\]]+)]""")
        .find(script)?.groupValues?.get(1) ?: failEmojiSync("找不到 $family 表情名称")
    val style = Regex("""\.hb-emoji-$family\s*\{([^}]+)}""")
        .find(css)?.groupValues?.get(1) ?: failEmojiSync("找不到 $family 表情样式")
    val url = spriteSource.find(style)?.groupValues?.get(1)?.let(::trustedEmojiSheet)
        ?: failEmojiSync("$family 表情图集地址无效")
    val grid = cssGrid("background-size", family).find(style) ?: failEmojiSync("找不到 $family 图集尺寸")
    val columns = grid.groupValues[1].toIntOrNull()?.takeIf { it in 1..32 } ?: failEmojiSync("图集列数无效")
    val rows = grid.groupValues[2].toIntOrNull()?.takeIf { it in 1..64 } ?: failEmojiSync("图集行数无效")
    val positions = Regex("""\.hb-emoji-${family}_([0-9]{1,8})\s*\{([^}]+)}""")
        .findAll(css).associate { it.groupValues[1] to it.groupValues[2] }
    val position = cssGrid("background-position", family)
    val items = buildJsonObject {
        for (entry in namesPattern.findAll(list)) {
            val name = (Json.parseToJsonElement(entry.groupValues[1]) as JsonPrimitive).content
            if (!validHeiboxEmojiName(name)) failEmojiSync("$family 表情名称无效")
            val id = entry.groupValues[2]
            val offset = positions[id]?.let(position::find) ?: failEmojiSync("缺少 ${family}_$id 的图集坐标")
            val x = offset.groupValues[1].toIntOrNull() ?: failEmojiSync("图集横坐标无效")
            val y = offset.groupValues[2].toIntOrNull() ?: failEmojiSync("图集纵坐标无效")
            put(name, buildJsonObject {
                put("id", id)
                put("column", Math.floorMod(-x, columns))
                put("row", Math.floorMod(-y, rows))
            })
        }
    }
    if (items.isEmpty() || items.size > columns * rows) failEmojiSync("$family 表情数量无效")
    return EmojiGroup(url, columns, rows, items)
}

private fun cssGrid(property: String, family: String) = Regex(
    """$property:\s*calc\(var\(--$family-length\)\s*\*\s*(-?\d{1,6})\)\s*calc\(var\(--$family-length\)\s*\*\s*(-?\d{1,6})\)""",
)

private fun trustedEmojiSheet(value: String): URI? {
    val uri = runCatching { URI(value) }.getOrNull() ?: return null
    if (uri.scheme !in setOf("http", "https") || uri.host !in setOf("imgheybox.max-c.com", "cdn.max-c.com") ||
        uri.userInfo != null || uri.port != -1 || uri.rawQuery != null || uri.rawFragment != null ||
        !Regex("""/heybox_web/emoji/(?:cube|cube2)/[A-Za-z0-9_-]+\.png""").matches(uri.rawPath.orEmpty())
    ) return null
    return URI("https", uri.host, uri.path, null)
}

private fun validateEmojiSheet(png: ByteArray, columns: Int, rows: Int) {
    if (png.size < 24 || !png.copyOfRange(0, 8).contentEquals(pngSignature) ||
        !png.copyOfRange(12, 16).contentEquals("IHDR".encodeToByteArray())
    ) failEmojiSync("图集不是有效的 PNG")
    val header = ByteBuffer.wrap(png, 16, 8)
    val width = header.int
    val height = header.int
    if (width !in columns..4096 || height !in rows..4096 || width % columns != 0 || height % rows != 0) {
        failEmojiSync("图集实际尺寸与样式表不匹配")
    }
}

private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

private val emojiHttpClient by lazy { newHeiboxHttpClient() }

private suspend fun downloadEmojiAsset(uri: URI, limit: Int): ByteArray = withTimeoutOrNull(25_000L) {
    val request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20)).GET().build()
    val response = emojiHttpClient.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream()).await()
    response.body().use { body ->
        if (response.statusCode() !in 200..299) failEmojiSync("${uri.host} 返回 HTTP ${response.statusCode()}")
        val bytes = runInterruptible(Dispatchers.IO) { body.readNBytes(limit + 1) }
        if (bytes.size > limit) failEmojiSync("官网资源超出大小限制")
        bytes
    }
} ?: failEmojiSync("读取 ${uri.host} 超时")

private fun failEmojiSync(message: String): Nothing = throw HeiboxRequestFailed("同步小黑盒表情失败：$message")
