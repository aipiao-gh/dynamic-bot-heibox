package top.colter.dynamic.heibox

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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

private val emojiCode = Regex("(?:cube|heygirl)_[^\\[\\]\\r\\n]{1,64}")
private val shortcode = Regex("\\[(${emojiCode.pattern})]")
private val emojiClass = Regex("hb-emoji-((?:cube|heygirl)_[0-9]+)")

internal fun heiboxHtmlEmoji(code: String?, classes: String?): String? =
    code?.takeIf(emojiCode::matches)
        ?: classes?.split(' ')?.firstNotNullOfOrNull { emojiClass.matchEntire(it)?.groupValues?.get(1) }

internal class HeiboxEmojis(private val directory: Path) {
    private val index by lazy(::loadIndex)
    private val sheets = mutableMapOf<String, BufferedImage>()
    private val images = mutableMapOf<Tile, MediaRef>()

    fun apply(update: SourceUpdate): SourceUpdate {
        val payload = update.payload as? DynamicPayload ?: return update
        val blocks = payload.blocks.map { block ->
            if (block !is TextBlock) return@map block
            val nodes = block.content.nodes.flatMap { node ->
                if (node is DynamicContentNodeText) split(node) else listOf(node)
            }
            if (nodes == block.content.nodes) block else block.copy(content = DynamicContent(nodes))
        }
        return if (blocks == payload.blocks) update else update.copy(payload = payload.copy(blocks = blocks))
    }

    private fun split(node: DynamicContentNodeText): List<DynamicContentNode> {
        val nodes = mutableListOf<DynamicContentNode>()
        var cursor = 0
        for (match in shortcode.findAll(node.text)) {
            val tile = index[match.groupValues[1]] ?: continue
            val image = image(tile) ?: continue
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
                    resource("${tile.sheet}.png")?.use(ImageIO::read) ?: return null
                }
                val width = sheet.width / tile.columns
                val height = sheet.height / tile.rows
                val image = sheet.getSubimage(tile.column * width, tile.row * height, width, height)
                Files.createDirectories(path.parent)
                val temp = Files.createTempFile(path.parent, "emoji-", ".png")
                try {
                    if (!ImageIO.write(image, "png", temp.toFile())) return null
                    try {
                        Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    } catch (_: AtomicMoveNotSupportedException) {
                        Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING)
                    }
                } finally {
                    Files.deleteIfExists(temp)
                }
            }
            MediaRef(path.toUri().toString(), MediaKind.EMOJI, mimeType = "image/png").also { images[tile] = it }
        } catch (_: IOException) {
            null
        }
    }

    private fun loadIndex(): Map<String, Tile> {
        val source = resource("index.json")?.bufferedReader()?.use { it.readText() } ?: return emptyMap()
        val groups = Json.parseToJsonElement(source) as JsonObject
        return buildMap {
            for ((group, value) in groups) {
                val config = value as JsonObject
                val sheet = requireNotNull(config.string("sprite"))
                val columns = requireNotNull(config.string("columns")?.toIntOrNull())
                val rows = requireNotNull(config.string("rows")?.toIntOrNull())
                for ((name, entry) in requireNotNull(config.obj("items"))) {
                    val attributes = entry as JsonObject
                    val id = requireNotNull(attributes.string("id"))
                    val column = requireNotNull(attributes.string("column")?.toIntOrNull())
                    val row = requireNotNull(attributes.string("row")?.toIntOrNull())
                    val tile = Tile(sheet, id, columns, rows, column, row)
                    put("${group}_$name", tile)
                    put("${group}_$id", tile)
                }
            }
        }
    }

    private fun resource(name: String) = HeiboxEmojis::class.java.getResourceAsStream("/heibox/emoji/$name")

    private data class Tile(val sheet: String, val id: String, val columns: Int, val rows: Int, val column: Int, val row: Int)
}
