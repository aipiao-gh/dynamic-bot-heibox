package top.colter.dynamic.heibox

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import top.colter.dynamic.core.data.DynamicContent
import top.colter.dynamic.core.data.DynamicContentNode
import top.colter.dynamic.core.data.DynamicContentNodeEmoji
import top.colter.dynamic.core.data.DynamicContentNodeText
import top.colter.dynamic.core.data.DynamicPayload
import top.colter.dynamic.core.data.MediaKind
import top.colter.dynamic.core.data.MediaRef
import top.colter.dynamic.core.data.SourceUpdate
import top.colter.dynamic.core.data.TextBlock
import java.awt.image.BufferedImage
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import javax.imageio.ImageIO

private const val EMOJI_NAME = "[^\\[\\]\\r\\n]{1,64}"
private val emojiName = Regex(EMOJI_NAME)
private val emojiCode = Regex("(?:cube|heygirl)_$EMOJI_NAME")
private val shortcode = Regex("\\[(${emojiCode.pattern})]")
private val emojiClass = Regex("hb-emoji-((?:cube|heygirl)_[0-9]+)")
private val webSheetName = Regex("web-[a-f0-9]{64}")
private val packagedSheetName = Regex("(?:cube|heygirl)-v[0-9]+")
private val emojiId = Regex("[0-9]{1,8}")

internal fun validHeiboxEmojiName(value: String): Boolean = emojiName.matches(value)

internal fun heiboxHtmlEmoji(code: String?, classes: String?): String? =
    code?.takeIf(emojiCode::matches)
        ?: classes?.split(' ')?.firstNotNullOfOrNull { emojiClass.matchEntire(it)?.groupValues?.get(1) }

internal class HeiboxEmojis(private val directory: Path, private val sync: HeiboxEmojiSync = HeiboxEmojiSync()) {
    private val index by lazy {
        resource("index.json")?.bufferedReader()?.use { readIndex(Json.parseToJsonElement(it.readText()) as JsonObject) }.orEmpty()
    }
    private val catalogPath = directory.resolve("catalog.json")
    private val sheetDirectory = directory.resolve("sprites")
    @Volatile private var online = readCachedCatalog()
    private val sheets = mutableMapOf<String, BufferedImage>()
    private val images = mutableMapOf<Tile, MediaRef>()

    suspend fun refresh() {
        val release = sync.download(online?.revision) ?: return
        withContext(Dispatchers.IO) { install(release) }
    }

    fun apply(update: SourceUpdate): SourceUpdate {
        val payload = update.payload as? DynamicPayload ?: return update
        val downloaded = online?.tiles.orEmpty()
        // The host renders DynamicPayload.title as plain text. Use the first rich-text block for emoji titles.
        val richTitle = payload.title?.let { split(DynamicContentNodeText(it), downloaded) }
            ?.takeIf { nodes -> nodes.any { it is DynamicContentNodeEmoji } }
        val blocks = payload.blocks.map { block ->
            if (block !is TextBlock) return@map block
            val nodes = block.content.nodes.flatMap { node ->
                if (node is DynamicContentNodeText) split(node, downloaded) else listOf(node)
            }
            if (nodes == block.content.nodes) block else block.copy(content = DynamicContent(nodes))
        }
        if (richTitle != null) {
            val titleBlock = TextBlock(DynamicContent(richTitle))
            return update.copy(payload = payload.copy(title = null, blocks = listOf(titleBlock) + blocks))
        }
        return if (blocks == payload.blocks) update else update.copy(payload = payload.copy(blocks = blocks))
    }

    private fun split(node: DynamicContentNodeText, downloaded: Map<String, Tile>): List<DynamicContentNode> {
        val nodes = mutableListOf<DynamicContentNode>()
        var cursor = 0
        for (match in shortcode.findAll(node.text)) {
            val code = match.groupValues[1]
            val image = downloaded[code]?.let(::image) ?: index[code]?.let(::image) ?: continue
            if (cursor < match.range.first) nodes.add(DynamicContentNodeText(node.text.substring(cursor, match.range.first)))
            nodes.add(DynamicContentNodeEmoji(match.value, image))
            cursor = match.range.last + 1
        }
        if (nodes.isEmpty()) return listOf(node)
        if (cursor < node.text.length) nodes.add(DynamicContentNodeText(node.text.substring(cursor)))
        return nodes
    }

    @Synchronized
    private fun image(tile: Tile): MediaRef? {
        images[tile]?.let { return it }
        return try {
            val path = directory.resolve(tile.sheet).resolve("${tile.id}.png").toAbsolutePath().normalize()
            if (!Files.isRegularFile(path) || Files.size(path) == 0L) {
                val sheet = sheets.getOrPut(tile.sheet) {
                    readSheet(tile.sheet) ?: return null
                }
                val width = sheet.width / tile.columns
                val height = sheet.height / tile.rows
                val image = sheet.getSubimage(tile.column * width, tile.row * height, width, height)
                writeAtomically(path) { temp ->
                    if (!ImageIO.write(image, "png", temp.toFile())) throw IOException("无法编码小黑盒表情")
                }
            }
            MediaRef(path.toUri().toString(), MediaKind.EMOJI, mimeType = "image/png").also { images[tile] = it }
        } catch (_: IOException) {
            null
        }
    }

    private fun readSheet(name: String): BufferedImage? = if (webSheetName.matches(name)) {
        Files.newInputStream(sheetDirectory.resolve("$name.png")).use(ImageIO::read)
    } else {
        resource("$name.png")?.use(ImageIO::read)
    }

    @Synchronized
    private fun install(release: HeiboxEmojiRelease) {
        val tiles = readIndex(release.groups, remote = true)
        require(tiles.isNotEmpty()) { "小黑盒表情目录为空" }
        for ((sheet, png) in release.sheets) {
            // Decode before publishing the catalog so a truncated or corrupt PNG cannot replace a working cache.
            requireNotNull(ImageIO.read(png.inputStream())) { "无法读取小黑盒表情图集" }
            writeAtomically(sheetDirectory.resolve("$sheet.png")) { Files.write(it, png) }
        }
        val catalog = buildJsonObject {
            put("revision", release.revision)
            put("groups", release.groups)
        }
        writeAtomically(catalogPath) { Files.writeString(it, catalog.toString()) }
        online = RemoteCatalog(release.revision, tiles)
        sheets.clear()
        images.clear()
    }

    private fun readCachedCatalog(): RemoteCatalog? {
        if (!Files.isRegularFile(catalogPath)) return null
        return runCatching {
            require(Files.size(catalogPath) in 1..1_000_000)
            val json = Json.parseToJsonElement(Files.readString(catalogPath)) as JsonObject
            val tiles = readIndex(requireNotNull(json.obj("groups")), remote = true)
            require(tiles.isNotEmpty() && tiles.values.all { Files.isRegularFile(sheetDirectory.resolve("${it.sheet}.png")) })
            RemoteCatalog(requireNotNull(json.string("revision")), tiles)
        }.getOrNull()
    }

    private fun readIndex(groups: JsonObject, remote: Boolean = false): Map<String, Tile> = buildMap {
        for ((group, value) in groups) {
            val config = value as JsonObject
            val sheet = requireNotNull(config.string("sprite"))
            require((if (remote) webSheetName else packagedSheetName).matches(sheet))
            val columns = requireNotNull(config.string("columns")?.toIntOrNull()?.takeIf { it in 1..32 })
            val rows = requireNotNull(config.string("rows")?.toIntOrNull()?.takeIf { it in 1..64 })
            for ((name, entry) in requireNotNull(config.obj("items"))) {
                val attributes = entry as JsonObject
                val id = requireNotNull(attributes.string("id")?.takeIf(emojiId::matches))
                val column = requireNotNull(attributes.string("column")?.toIntOrNull()?.takeIf { it in 0 until columns })
                val row = requireNotNull(attributes.string("row")?.toIntOrNull()?.takeIf { it in 0 until rows })
                val tile = Tile(sheet, id, columns, rows, column, row)
                put("${group}_$name", tile)
                put("${group}_$id", tile)
            }
        }
    }

    private fun writeAtomically(path: Path, write: (Path) -> Unit) {
        Files.createDirectories(path.parent)
        val temp = Files.createTempFile(path.parent, "emoji-", ".tmp")
        try {
            write(temp)
            try {
                Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun resource(name: String) = HeiboxEmojis::class.java.getResourceAsStream("/heibox/emoji/$name")

    private data class RemoteCatalog(val revision: String, val tiles: Map<String, Tile>)
    private data class Tile(val sheet: String, val id: String, val columns: Int, val rows: Int, val column: Int, val row: Int)
}
