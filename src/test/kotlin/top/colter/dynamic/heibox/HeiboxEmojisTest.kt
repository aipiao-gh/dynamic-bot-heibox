package top.colter.dynamic.heibox

import org.junit.jupiter.api.io.TempDir
import top.colter.dynamic.core.data.DynamicContentNodeEmoji
import top.colter.dynamic.core.data.DynamicContentNodeText
import top.colter.dynamic.core.data.DynamicPayload
import top.colter.dynamic.core.data.ImageGridBlock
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
import kotlin.test.assertNull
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

    @Test
    fun `share preview draws title and body emojis and discards attachment cache paths`(@TempDir directory: Path) {
        val link = assertNotNull(parseHeiboxLink("https://www.xiaoheihe.cn/app/bbs/link/aa123"))
        val detail = unpackResponse(200, """{
          "status":"ok","result":{"link":{"body":{"link_id":123,"title":"电阻蜘蛛[cube_喜欢]","user":{"userid":4},
            "text":[{"text":"<p>最完美的小蜘蛛[cube_喜欢]</p><p>电阻很大[cube_流口水]</p>"},
              {"text":"/storage/emulated/0/Android/data/com.max.xiaoheihe/cache/optimizer_output/97da3faaa21021a035535be382584d38535fb759d9be28ef9461bd8c7e5626f03@1280.0x1280.0.jpeg"},
              {"text":"file:///storage/emulated/0/Android/data/com.max.xiaoheihe/cache/optimizer_output/6594e7e69187cdfc554ee8f5a5d6b3f10e09c36228ba28e7d00bfba8c0b55446@1280.0x1280.0.jpeg"}],
            "images":["https://imgheybox.max-c.com/spider.png","https://imgheybox.max-c.com/spider2.png"]
          }}}}
        """)
        val update = HeiboxEmojis(directory).apply(parseLinkedPost(detail, link))
        val payload = assertIs<DynamicPayload>(update.payload)
        assertNull(payload.title)
        val title = assertIs<TextBlock>(payload.blocks[0]).content
        assertEquals(listOf("电阻蜘蛛", "[cube_喜欢]"), title.nodes.map { it.text })
        val titleEmoji = assertNotNull(assertIs<DynamicContentNodeEmoji>(title.nodes.last()).image)
        val body = assertIs<TextBlock>(payload.blocks[1]).content
        assertEquals("最完美的小蜘蛛[cube_喜欢]\n电阻很大[cube_流口水]", body.plainText)
        val bodyEmojis = body.nodes.filterIsInstance<DynamicContentNodeEmoji>()
        assertEquals(listOf("[cube_喜欢]", "[cube_流口水]"), bodyEmojis.map { it.text })
        assertEquals(titleEmoji, bodyEmojis.first().image)
        val droolEmoji = assertNotNull(bodyEmojis.last().image)
        val tile = ImageIO.read(Path.of(URI(droolEmoji.uri)).toFile())
        assertTrue((0 until tile.width).any { x -> (0 until tile.height).any { y -> tile.getRGB(x, y) ushr 24 != 0 } })
        assertEquals(2, assertIs<ImageGridBlock>(payload.blocks[2]).images.size)
    }

    @Test
    fun `renders inline emojis across multiple interleaved article text blocks`(@TempDir directory: Path) {
        val link = assertNotNull(parseHeiboxLink("https://www.xiaoheihe.cn/app/bbs/link/art101"))
        val detail = unpackResponse(200, """{
          "status":"ok","result":{"link":{"body":{
            "link_id":"art101","link_style":101,"title":"文章标题","user":{"userid":4,"username":"作者"},
            "text":"[{\"type\":\"html\",\"text\":\"<p>前半段[cube_喜欢]</p>\"},{\"type\":\"img\",\"url\":\"https://imgheybox1.max-c.com/p1.png\"},{\"type\":\"html\",\"text\":\"<p>后半段[cube_哭泣]</p>\"}]"
          }}}
        }""")
        val update = HeiboxEmojis(directory).apply(parseLinkedPost(detail, link))
        val payload = assertIs<DynamicPayload>(update.payload)
        assertEquals(3, payload.blocks.size)
        val first = assertIs<TextBlock>(payload.blocks[0]).content
        assertEquals(listOf("前半段", "[cube_喜欢]"), first.nodes.map { it.text })
        assertEquals(1, first.nodes.filterIsInstance<DynamicContentNodeEmoji>().size)
        assertEquals(listOf("https://imgheybox1.max-c.com/p1.png"), assertIs<ImageGridBlock>(payload.blocks[1]).images.map { it.image.uri })
        val second = assertIs<TextBlock>(payload.blocks[2]).content
        assertEquals(listOf("后半段", "[cube_哭泣]"), second.nodes.map { it.text })
        assertEquals(1, second.nodes.filterIsInstance<DynamicContentNodeEmoji>().size)
    }
}
