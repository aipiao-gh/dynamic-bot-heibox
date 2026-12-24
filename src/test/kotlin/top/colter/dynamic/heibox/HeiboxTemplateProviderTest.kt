package top.colter.dynamic.heibox

import top.colter.dynamic.core.plugin.TemplatePurposes
import top.colter.dynamic.core.plugin.TemplateTypes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HeiboxTemplateProviderTest {
    @Test
    fun `declares only subscription and link parsing slots with game extra fields`() {
        val plugin = HeiboxPublisherPlugin()
        val slots = plugin.messageTemplates
        assertEquals(
            setOf(TemplatePurposes.SUBSCRIPTION, TemplatePurposes.LINK_PARSING),
            slots.map { it.purpose }.toSet(),
        )
        assertEquals(4, slots.size)
        val game = assertNotNull(slots.firstOrNull { it.purpose == TemplatePurposes.LINK_PARSING && it.type == "game" })
        assertEquals("游戏", game.label)
        assertEquals(false, game.allowMentionAll)
        val keys = game.extraFields.map { it.key }.toSet()
        assertTrue(setOf("score", "price", "discount", "lowestPrice", "developer", "platforms", "tags").all { it in keys })
        assertTrue("title" !in keys) // title 复用内置字段，并通过 sampleValues 覆写示例
        assertEquals("深岩银河", game.sampleValues["title"])
        assertTrue(slots.any { it.purpose == TemplatePurposes.SUBSCRIPTION && it.type == TemplateTypes.DYNAMIC })
        assertTrue(slots.any { it.purpose == TemplatePurposes.LINK_PARSING && it.type == TemplateTypes.USER })
    }
}
