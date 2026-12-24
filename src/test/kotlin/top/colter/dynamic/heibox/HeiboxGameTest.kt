package top.colter.dynamic.heibox

import top.colter.dynamic.core.data.DynamicMediaCardKind
import top.colter.dynamic.core.data.DynamicPayload
import top.colter.dynamic.core.data.MediaCardBlock
import top.colter.dynamic.core.data.MediaCardStyle
import top.colter.dynamic.core.data.PublisherKind
import top.colter.dynamic.core.data.TextBlock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HeiboxGameTest {
    @Test
    fun `maps full pc game detail into large product card and structured body`() {
        val longIntro = "《深岩银河》是一款多人合作类第一人称射击游戏。" + "可破坏地形与程序生成洞穴。".repeat(30)
        val parsed = assertNotNull(
            parseHeiboxLink("https://api.xiaoheihe.cn/game/share_game_detail?appid=bfd5698b13ec&game_type=pc"),
        )
        val result = unpackResponse(
            200,
            """{
              "status":"ok","result":{
                "steam_appid":548430,"appid":548430,"is_free":false,
                "name":"深岩银河","name_en":"Deep Rock Galactic",
                "image":"https://heyboxbj.max-c.com/gameimg/548430.jpg",
                "appicon":"https://imgheybox.max-c.com/web/icon.webp",
                "score":"9.6",
                "comment_stats":{"score_comment":10181},
                "price":{"is_lowest":0,"new_lowest":0,"current":"32.4","initial":"108","discount":70,"lowest_price":"27","deadline_date":"剩余11天"},
                "heybox_price":{"coupon_info":{"final_price":"30"}},
                "platforms":["steam","xbox","ps4"],
                "menu_v2":[
                  {"type":"release_date","value":"2020年05月13日"},
                  {"type":"developer","value":"Ghost Ship Games"},
                  {"type":"publisher","value":"Coffee Stain"}
                ],
                "common_tags":[
                  {"type":"steam_aggre","desc_list":["中文","单人/多人","联网  \uF0DA"]},
                  {"type":"simple_tag","desc":"近期热销"},
                  {"type":"simple_tag","desc":"动作"},
                  {"type":"simple_tag","desc":"合作"},
                  {"type":"simple_tag","desc":"第一人称射击"}
                ],
                "user_num":{"game_data":[
                  {"desc":"当前在线","value":"7190","hb_rich_text":{"attrs":[{"type":"text","text":"7190"}]}},
                  {"desc":"史低价格","value":"￥27","hb_rich_text":{"attrs":[{"type":"text","text":"￥"},{"type":"text","text":"27"}]}},
                  {"desc":"15日在线趋势","value":"-"},
                  {"desc":"全语言好评率","value":"97%","hb_rich_text":{"attrs":[{"type":"image","image":"https://imgheybox.max-c.com/i.png"},{"type":"text","text":"97%"}]}},
                  {"desc":"昨日峰值在线","value":"1.4","hb_rich_text":{"attrs":[{"type":"text","text":"1.4"},{"type":"text","text":"万"}]}},
                  {"desc":"全球销量排行","value":"#389","hb_rich_text":{"attrs":[{"type":"text","text":"#389"}]}},
                  {"desc":"小黑盒玩家数","value":"307.0","hb_rich_text":{"attrs":[{"type":"text","text":"307.0"},{"type":"text","text":"万"}]}},
                  {"desc":"平均游戏时间","value":"54.4h","hb_rich_text":{"attrs":[{"type":"text","text":"54.4"},{"type":"spacer","width":1},{"type":"text","text":"h"}]}}
                ]},
                "about_the_game":"$longIntro",
                "share_url":"https://api.xiaoheihe.cn/game/share_game_detail?appid=bfd5698b13ec&game_type=pc"
              }
            }""",
        )

        val update = parseLinkedGame(result, parsed, "pc", "bfd5698b13ec", nowEpochSeconds = 1_798_000_000L)
        assertEquals("game", update.templateType)
        assertEquals("深岩银河", update.templateFields["title"])
        assertEquals("Deep Rock Galactic", update.templateFields["englishName"])
        assertEquals("9.6", update.templateFields["score"])
        assertEquals("10181", update.templateFields["scoreCount"])
        assertEquals("￥32.4", update.templateFields["price"])
        assertEquals("￥108", update.templateFields["originalPrice"])
        assertEquals("-70%", update.templateFields["discount"])
        assertEquals("史低￥27", update.templateFields["lowestPrice"])
        assertEquals("97%", update.templateFields["favorRate"])
        assertEquals("Ghost Ship Games", update.templateFields["developer"])
        assertEquals("Coffee Stain", update.templateFields["publisher"])
        assertEquals("Steam / Xbox / PS4", update.templateFields["platforms"])
        assertEquals(PublisherKind.OTHER, update.publisher.key.kind)
        assertEquals("game:pc:548430", update.publisher.externalId)
        assertEquals("深岩银河", update.publisher.name)
        assertEquals("https://imgheybox.max-c.com/web/icon.webp", update.publisher.avatar.uri)
        assertEquals(1_798_000_000L, update.occurredAtEpochSeconds)
        assertEquals("https://www.xiaoheihe.cn/app/topic/game/pc/bfd5698b13ec", update.link)

        val payload = update.payload as DynamicPayload
        assertEquals(2, payload.blocks.size)
        val cardBlock = payload.blocks[0] as MediaCardBlock
        assertEquals(MediaCardStyle.LARGE, cardBlock.style)
        assertEquals(DynamicMediaCardKind.PRODUCT, cardBlock.card.kind)
        assertEquals("heibox.game.pc", cardBlock.card.sourceKind)
        assertEquals("深岩银河 / Deep Rock Galactic", cardBlock.card.title)
        assertEquals("9.6分", cardBlock.card.badge)
        assertEquals("￥32.4 (-70% · 史低￥27) · 好评97%", cardBlock.card.info)
        assertEquals("https://heyboxbj.max-c.com/gameimg/548430.jpg", cardBlock.card.cover?.uri)
        assertTrue(cardBlock.card.description.contains("2020年05月13日 · Ghost Ship Games · Steam/Xbox/PS4"))
        assertTrue(cardBlock.card.description.contains("标签：中文 · 单人/多人 · 联网 · 近期热销 · 动作 · 合作"))
        assertFalse(cardBlock.card.description.contains("\uF0DA"))

        val body = (payload.blocks[1] as TextBlock).content.plainText
        assertTrue(body.contains("评分：小黑盒 9.6（10181人评分）"))
        assertTrue(body.contains("价格：￥32.4（原价 ￥108，-70%） · 史低￥27 · 剩余11天 · 黑盒券后 ￥30"))
        assertTrue(body.contains("当前在线：7190"))
        assertTrue(body.contains("昨日峰值在线：1.4万"))
        assertTrue(body.contains("小黑盒玩家数：307.0万"))
        assertTrue(body.contains("平均游戏时间：54.4h"))
        assertTrue(body.contains("全球销量排行：#389"))
        assertFalse(body.contains("15日在线趋势"))
        assertFalse(body.contains("史低价格："))
        assertTrue(body.contains("简介：\n"))
        assertTrue(body.endsWith("..."))
    }

    @Test
    fun `supports free mobile games with minimal fields and rejects missing title`() {
        val parsed = assertNotNull(parseHeiboxLink("https://www.xiaoheihe.cn/app/topic/game/mobile/m42"))
        val minimal = unpackResponse(
            200,
            """{
              "status":"ok","result":{
                "appid":"m42","name":"示例手游","is_free":true,
                "follow_num_str":"12.3w",
                "about_the_game":"<p>第一段简介</p><p>第二段简介</p>"
              }
            }""",
        )
        val update = parseLinkedGame(minimal, parsed, "mobile", "m42", nowEpochSeconds = 1_798_000_000L)
        assertEquals("game", update.templateType)
        assertEquals("免费", update.templateFields["price"])
        assertEquals(null, update.templateFields["discount"])
        val payload = update.payload as DynamicPayload
        val card = (payload.blocks[0] as MediaCardBlock).card
        assertEquals(MediaCardStyle.SMALL, (payload.blocks[0] as MediaCardBlock).style)
        assertEquals("免费", card.badge)
        assertEquals("免费游玩", card.info)

        val body = (payload.blocks[1] as TextBlock).content.plainText
        assertTrue(body.contains("价格：免费游玩"))
        assertTrue(body.contains("关注人数：12.3w"))
        assertTrue(body.contains("简介：\n第一段简介\n第二段简介"))

        val missingName = unpackResponse(200, """{"status":"ok","result":{"appid":"x1"}}""")
        assertFailsWith<HeiboxRequestFailed> {
            parseLinkedGame(missingName, parsed, "pc", "x1", nowEpochSeconds = 1_798_000_000L)
        }
    }
}
