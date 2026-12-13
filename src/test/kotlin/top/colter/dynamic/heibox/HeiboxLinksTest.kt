package top.colter.dynamic.heibox

import top.colter.dynamic.core.data.DynamicPayload
import top.colter.dynamic.core.data.ImageGridBlock
import top.colter.dynamic.core.data.TextBlock
import top.colter.dynamic.core.link.LinkKinds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HeiboxLinksTest {
    @Test
    fun `recognizes website posts and app share text without tracking parameters`() {
        val appShare = "【小黑盒】帖子标题 https://api.xiaoheihe.cn/v3/bbs/app/api/web/share?h_src=share&link_id=abc123。"
        val siteLink = "https://www.xiaoheihe.cn/app/bbs/link/abc123?from=share"
        val parsed = assertNotNull(parseHeiboxLink(appShare))
        assertEquals(LinkKinds.DYNAMIC, parsed.kind)
        assertEquals("abc123", parsed.targetId)
        assertEquals(parseHeiboxLink(siteLink)?.normalizedUrl, parsed.normalizedUrl)
        assertEquals("123", parseHeiboxLink("https://www.xiaoheihe.cn/bbs/post_share?link_id=123")?.targetId)
        assertEquals(LinkKinds.USER, parseHeiboxLink("https://www.xiaoheihe.cn/app/user/profile/123")?.kind)
    }

    @Test
    fun `only known website hosts and unambiguous post identifiers match`() {
        assertNull(parseHeiboxLink("https://evil.example/app/bbs/link/123"))
        assertNull(parseHeiboxLink("https://www.xiaoheihe.cn.evil.example/app/bbs/link/123"))
        assertNull(parseHeiboxLink("https://www.xiaoheihe.cn:8080/app/bbs/link/123"))
        assertNull(parseHeiboxLink("https://api.xiaoheihe.cn/v3/bbs/app/api/web/share?link_id=123&link_id=456"))
        assertNull(parseHeiboxLink("https://www.xiaoheihe.cn/app/bbs/home"))
    }

    @Test
    fun `maps public share detail to a canonical post with plain text and trusted images`() {
        val parsed = assertNotNull(parseHeiboxLink("https://www.xiaoheihe.cn/app/bbs/link/abc123"))
        val result = unpackResponse(200, """{
          "status":"ok","result":{"link":{"body":{
            "link_id":456,"title":"示例标题","create_time":1700000000,
            "user":{"userid":123,"username":"示例作者"},
            "text":"[{\"text\":\"<p>一段正文</p><p>下一段</p><img data-original='https://imgheybox.max-c.com/cover.png'><img src='https://example.com/external.png'>\"}]"
          }}}
        }""")
        val update = parseLinkedPost(result, parsed)
        assertEquals("456", update.key.externalId)
        assertEquals("123", update.publisher.externalId)
        assertEquals("示例作者", update.publisher.name)
        val payload = assertIs<DynamicPayload>(update.payload)
        assertEquals("示例标题", payload.title)
        assertTrue(assertIs<TextBlock>(payload.blocks[0]).content.plainText.contains("一段正文\n下一段"))
        assertEquals(listOf("https://imgheybox.max-c.com/cover.png"), assertIs<ImageGridBlock>(payload.blocks[1]).images.map { it.image.uri })
    }

    @Test
    fun `skips local android cache paths inside image blocks while keeping image urls`() {
        val parsed = assertNotNull(parseHeiboxLink("https://www.xiaoheihe.cn/app/bbs/link/2d4b72f6c4a1"))
        val result = unpackResponse(200, """{
          "status":"ok","result":{"link":{"body":{
            "link_id":"2d4b72f6c4a1","title":"测试标题","create_time":1700000000,
            "user":{"userid":123,"username":"示例作者"},
            "text":"[{\"text\":\"正文第一行\\n正文第二行\",\"type\":\"text\"},{\"height\":\"1404\",\"text\":\"/data/user/0/com.max.xiaoheihe/cache/1797142557826-1983670255.png\",\"type\":\"img\",\"url\":\"https://imgheybox1.max-c.com/bbs/thumb.png\",\"width\":\"1404\"}]"
          }}}
        }""")
        val update = parseLinkedPost(result, parsed)
        val payload = assertIs<DynamicPayload>(update.payload)
        assertEquals("正文第一行\n正文第二行", assertIs<TextBlock>(payload.blocks[0]).content.plainText)
        assertEquals(listOf("https://imgheybox1.max-c.com/bbs/thumb.png"), assertIs<ImageGridBlock>(payload.blocks[1]).images.map { it.image.uri })
    }
}
