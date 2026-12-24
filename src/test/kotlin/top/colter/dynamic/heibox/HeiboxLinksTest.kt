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

    @Test
    fun `preserves interleaved text and image order for articles across json blocks and inline html`() {
        val parsed = assertNotNull(parseHeiboxLink("https://www.xiaoheihe.cn/app/bbs/link/658f73040e7c"))
        val result = unpackResponse(200, """{
          "status":"ok","result":{"link":{"body":{
            "link_id":"658f73040e7c","link_style":101,"title":"长文攻略","create_time":1700000000,
            "user":{"userid":123,"username":"攻略作者"},
            "text":"[{\"type\":\"html\",\"text\":\"<p>开篇导语</p><img data-original='https://imgheybox1.max-c.com/inline1.png'><p>第一部分</p>\"},{\"type\":\"img\",\"text\":\"/data/user/0/com.max.xiaoheihe/cache/1.png\",\"url\":\"https://imgheybox1.max-c.com/block2.png\"},{\"type\":\"html\",\"text\":\"<p>总结收尾</p>\"}]",
            "thumbs":["https://imgheybox1.max-c.com/thumb-duplicate.png"]
          }}}
        }""")
        val update = parseLinkedPost(result, parsed)
        val payload = assertIs<DynamicPayload>(update.payload)
        assertEquals(5, payload.blocks.size)
        assertEquals("开篇导语", assertIs<TextBlock>(payload.blocks[0]).content.plainText)
        assertEquals(listOf("https://imgheybox1.max-c.com/inline1.png"), assertIs<ImageGridBlock>(payload.blocks[1]).images.map { it.image.uri })
        assertEquals("第一部分", assertIs<TextBlock>(payload.blocks[2]).content.plainText)
        assertEquals(listOf("https://imgheybox1.max-c.com/block2.png"), assertIs<ImageGridBlock>(payload.blocks[3]).images.map { it.image.uri })
        assertEquals("总结收尾", assertIs<TextBlock>(payload.blocks[4]).content.plainText)
    }

    @Test
    fun `keeps normal posts grouping images at the end even when blocks interleave`() {
        val parsed = assertNotNull(parseHeiboxLink("https://www.xiaoheihe.cn/app/bbs/link/2d4b72f6c4a1"))
        val result = unpackResponse(200, """{
          "status":"ok","result":{"link":{"body":{
            "link_id":"2d4b72f6c4a1","link_style":100,"title":"普通帖","create_time":1700000000,
            "user":{"userid":123,"username":"普通作者"},
            "text":"[{\"type\":\"text\",\"text\":\"第一段\"},{\"type\":\"img\",\"url\":\"https://imgheybox1.max-c.com/1.png\"},{\"type\":\"text\",\"text\":\"第二段\"},{\"type\":\"img\",\"url\":\"https://imgheybox1.max-c.com/2.png\"}]"
          }}}
        }""")
        val update = parseLinkedPost(result, parsed)
        val payload = assertIs<DynamicPayload>(update.payload)
        assertEquals(2, payload.blocks.size)
        assertEquals("第一段\n第二段", assertIs<TextBlock>(payload.blocks[0]).content.plainText)
        assertEquals(
            listOf("https://imgheybox1.max-c.com/1.png", "https://imgheybox1.max-c.com/2.png"),
            assertIs<ImageGridBlock>(payload.blocks[1]).images.map { it.image.uri },
        )
        assertNull(parseArticlePayloadFromDetail(result))
    }

    @Test
    fun `truncates long articles cleanly without trailing orphaned images and supports author prefix`() {
        val longParagraph = "测".repeat(1805)
        val result = unpackResponse(200, """{
          "status":"ok","result":{"link":{"body":{
            "link_id":"art001","link_style":101,"title":"超长文章","create_time":1700000000,
            "user":{"userid":123,"username":"作者"},
            "text":"[{\"type\":\"html\",\"text\":\"<p>$longParagraph</p>\"},{\"type\":\"img\",\"url\":\"https://imgheybox1.max-c.com/after-limit.png\"}]"
          }}}
        }""")
        val payload = assertNotNull(parseArticlePayloadFromDetail(result, authorPrefix = "作者 攻略君"))
        assertEquals(1, payload.blocks.size)
        val text = assertIs<TextBlock>(payload.blocks[0]).content.plainText
        assertTrue(text.startsWith("作者 攻略君\n"))
        assertTrue(text.endsWith("..."))
    }

    @Test
    fun `recognizes game share and topic links and rejects ambiguous game urls`() {
        val appShare = "【小黑盒】深岩银河 https://api.xiaoheihe.cn/game/share_game_detail?appid=bfd5698b13ec&game_type=pc&h_camp=game&h_src=YXBwX3NoYXJl。"
        val webShare = "https://www.xiaoheihe.cn/game/share_game_detail?appid=bfd5698b13ec&game_type=pc&title=%E6%B7%B1%E5%B2%A9%E9%93%B6%E6%B2%B3"
        val topicGame = "https://www.xiaoheihe.cn/app/topic/game/pc/bfd5698b13ec?from=share"

        val parsedApp = assertNotNull(parseHeiboxLink(appShare))
        assertEquals(HEIBOX_GAME_LINK_KIND, parsedApp.kind)
        assertEquals("pc:bfd5698b13ec", parsedApp.targetId)
        assertEquals("https://www.xiaoheihe.cn/app/topic/game/pc/bfd5698b13ec", parsedApp.normalizedUrl)
        assertEquals(parsedApp.normalizedUrl, parseHeiboxLink(webShare)?.normalizedUrl)
        assertEquals(parsedApp.normalizedUrl, parseHeiboxLink(topicGame)?.normalizedUrl)

        val defaultType = assertNotNull(parseHeiboxLink("https://api.xiaoheihe.cn/game/share_game_detail?appid=548430"))
        assertEquals("pc:548430", defaultType.targetId)

        val consoleGame = assertNotNull(parseHeiboxLink("https://www.xiaoheihe.cn/app/topic/game/console/abc123"))
        assertEquals("console:abc123", consoleGame.targetId)
        val mobileGame = assertNotNull(parseHeiboxLink("https://api.xiaoheihe.cn/game/share_game_detail?appid=m1001&game_type=mobile"))
        assertEquals("mobile:m1001", mobileGame.targetId)

        assertNull(parseHeiboxLink("https://www.xiaoheihe.cn.evil.example/game/share_game_detail?appid=bfd5698b13ec"))
        assertNull(parseHeiboxLink("https://api.xiaoheihe.cn/game/share_game_detail?appid=123&appid=456"))
        assertNull(parseHeiboxLink("https://api.xiaoheihe.cn/game/share_game_detail?appid=123&game_type=pc&game_type=console"))
        assertNull(parseHeiboxLink("https://www.xiaoheihe.cn/app/topic/game/pc"))
    }
}
