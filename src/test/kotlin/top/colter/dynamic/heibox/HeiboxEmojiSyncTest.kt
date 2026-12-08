package top.colter.dynamic.heibox

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import top.colter.dynamic.core.data.DynamicContentNodeEmoji
import top.colter.dynamic.core.data.DynamicPayload
import top.colter.dynamic.core.data.TextBlock
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class HeiboxEmojiSyncTest {
    @Test
    fun `downloads new emoji and reuses the saved catalog after restart`(@TempDir directory: Path) = runBlocking {
        val website = Website()
        val emojis = HeiboxEmojis(directory, website.sync)
        assertNull(renderedEmoji(emojis, "cube_新表情"))
        emojis.refresh()
        val newEmoji = assertNotNull(renderedEmoji(emojis, "cube_新表情"))
        assertEquals(newEmoji.image, renderedEmoji(emojis, "cube_195")?.image)
        assertNotNull(renderedEmoji(emojis, "heygirl_测试"))
        assertNotNull(renderedEmoji(emojis, "cube_哭泣"))

        val restarted = HeiboxEmojis(directory, website.sync)
        val earlierRequests = website.requests.size
        restarted.refresh()
        assertEquals(listOf(HEIBOX_HOME), website.requests.drop(earlierRequests))
        val path = Path.of(URI(assertNotNull(newEmoji.image).uri))
        assertEquals(0xFF123456.toInt(), ImageIO.read(path.toFile()).getRGB(0, 0))
        assertEquals(newEmoji.image, renderedEmoji(restarted, "cube_新表情")?.image)
    }

    @Test
    fun `an invalid remote revision leaves the previous catalog available`(@TempDir directory: Path) = runBlocking {
        val website = Website()
        val emojis = HeiboxEmojis(directory, website.sync)
        emojis.refresh()
        val saved = assertNotNull(renderedEmoji(emojis, "cube_新表情")).image

        website.revision = "b"
        website.cubeSheet = "not a png".encodeToByteArray()
        assertFailsWith<HeiboxRequestFailed> { emojis.refresh() }
        assertEquals(saved, renderedEmoji(emojis, "cube_新表情")?.image)
        assertEquals(saved, renderedEmoji(HeiboxEmojis(directory), "cube_新表情")?.image)
    }

    private fun renderedEmoji(emojis: HeiboxEmojis, code: String): DynamicContentNodeEmoji? {
        val post = HeiboxPost("123", 1_700_000_000, null, null, "[$code]", emptyList(), false)
        val result = emojis.apply(post.toUpdate(HeiboxTopic("43", "CS2", "").publisherInfo()))
        return assertIs<TextBlock>(assertIs<DynamicPayload>(result.payload).blocks.single()).content.nodes.single()
            as? DynamicContentNodeEmoji
    }

    private class Website {
        var revision = "a"
        var cubeSheet = sprite()
        val requests = mutableListOf<String>()
        val sync = HeiboxEmojiSync { uri, _ ->
            requests += uri.toString()
            when {
                uri.toString() == HEIBOX_HOME -> """
                    <script src="${ASSETS}index-$revision.js"></script>
                    <link href="${ASSETS}index-$revision.css">
                    <script data-src="${ASSETS}index-legacy-$revision.js"></script>
                """.encodeToByteArray()
                uri.path.endsWith(".js") -> """
                    const a$=[{name:"新表情",id:"195",unicode:"e02f"}];
                    const b$=[{name:"测试",id:"11",unicode:"e019"}];
                    const x={type:"cube",list:a$},y={type:"heygirl",list:b$};
                """.encodeToByteArray()
                uri.path.endsWith(".css") -> """
                    .hb-emoji-cube{background-image:url(https://imgheybox.max-c.com/heybox_web/emoji/cube/demo.png);background-size:calc(var(--cube-length) * 2) calc(var(--cube-length) * 2)}
                    .hb-emoji-cube_195{background-position:calc(var(--cube-length) * 1) calc(var(--cube-length) * 2)}
                    .hb-emoji-heygirl{background-image:url(http://cdn.max-c.com/heybox_web/emoji/cube2/demo.png);background-size:calc(var(--heygirl-length) * 2) calc(var(--heygirl-length) * 2)}
                    .hb-emoji-heygirl_11{background-position:calc(var(--heygirl-length) * 1) calc(var(--heygirl-length) * 2)}
                """.encodeToByteArray()
                uri.host == "imgheybox.max-c.com" && uri.scheme == "https" -> cubeSheet
                uri.host == "cdn.max-c.com" && uri.scheme == "https" -> sprite()
                else -> error("Unexpected request: $uri")
            }
        }

        companion object {
            const val ASSETS = "https://static.max-c.com/static/heybox/webapp/@heybox-spa/website/app/"

            fun sprite(): ByteArray {
                val image = BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB)
                image.setRGB(2, 0, 0xFF123456.toInt())
                return ByteArrayOutputStream().use { output ->
                    ImageIO.write(image, "png", output)
                    output.toByteArray()
                }
            }
        }
    }
}
