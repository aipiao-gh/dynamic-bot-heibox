package top.colter.dynamic.heibox

import org.junit.jupiter.api.io.TempDir
import top.colter.dynamic.core.data.DynamicContentNodeEmoji
import top.colter.dynamic.core.data.DynamicContentNodeText
import top.colter.dynamic.core.data.DynamicPayload
import top.colter.dynamic.core.data.MediaKind
import top.colter.dynamic.core.data.TextBlock
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HeiboxEmojisTest {
    @Test
    fun `subscription summary renders consecutive official emojis in their original order`(@TempDir directory: Path) {
        val author = HeiboxTopic("43", "CS2", "").publisherInfo()
        val post = HeiboxPost("123", 1_700_000_000, "测试", null, "没人玩了吗[cube_哭泣][cube_哭泣]吗[cube_未知]", emptyList(), false)
        val update = HeiboxEmojis(directory).apply(post.toUpdate(author))
        val content = assertIs<TextBlock>(assertIs<DynamicPayload>(update.payload).blocks.single()).content
        assertEquals(4, content.nodes.size)
        assertEquals("没人玩了吗", assertIs<DynamicContentNodeText>(content.nodes[0]).text)
        val image = assertNotNull(assertIs<DynamicContentNodeEmoji>(content.nodes[1]).image)
        assertEquals(image, assertIs<DynamicContentNodeEmoji>(content.nodes[2]).image)
        assertEquals(MediaKind.EMOJI, image.kind)
        assertEquals("吗[cube_未知]", assertIs<DynamicContentNodeText>(content.nodes[3]).text)
        val imagePath = Path.of(URI(image.uri))
        assertTrue(Files.isRegularFile(imagePath))
        val tile = ImageIO.read(imagePath.toFile())
        assertEquals(60, tile.width)
        assertEquals(60, tile.height)
        assertTrue((0 until tile.width).any { x -> (0 until tile.height).any { y -> tile.getRGB(x, y) ushr 24 != 0 } })
    }

    @Test
    fun `post preview recognizes html emoji markers and leaves content images separate`(@TempDir directory: Path) {
        val link = assertNotNull(parseHeiboxLink("https://www.xiaoheihe.cn/app/bbs/link/aa123"))
        val detail = unpackResponse(200, """{
          "status":"ok","result":{"link":{"body":{"link_id":123,"title":"测试","user":{"userid":4,"username":"作者"},
            "text":[{"text":"<p>前面<span data-emoji='cube_哭泣'>[cube_哭泣]</span><span class='hb-emoji hb-emoji-heygirl_11'></span>后面</p>"}]
          }}}
        }""")
        val update = HeiboxEmojis(directory).apply(parseLinkedPost(detail, link))
        val body = assertIs<TextBlock>(assertIs<DynamicPayload>(update.payload).blocks.single()).content
        assertEquals(listOf("前面", "[cube_哭泣]", "[heygirl_11]", "后面"), body.nodes.map { it.text })
        assertEquals(2, body.nodes.filterIsInstance<DynamicContentNodeEmoji>().size)
    }
}
