package top.colter.dynamic.heibox

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HeiboxDataTest {
    @Test
    fun `nickname search skips non user rows and preserves distinct accounts with similar names`() {
        val result = unpackResponse(200, """{
          "status":"ok","result":{"items":[
            {"type":"user","info":{"userid":12786774,"username":"Aipiao","avatar":"https://imgheybox.max-c.com/avatar.png"}},
            {"type":"space","info":{"height":8}},
            {"type":"user","info":{"userid":"32753828","username":"aipiao"}},
            {"type":"user","info":{"userid":"12786774","username":"Aipiao"}},
            {"type":"user","info":{"userid":"","username":"无效记录"}}
          ]}
        }""")
        val candidates = parseAuthorSearch(result)
        assertEquals(listOf("12786774", "32753828"), candidates.map { it.externalId })
        assertEquals(listOf("Aipiao", "aipiao"), candidates.map { it.name })
        assertEquals("https://imgheybox.max-c.com/avatar.png", candidates.first().avatar.uri)
    }

    @Test
    fun `author UID and official profile URL resolve to the same publisher key`() {
        val id = "30664023"
        assertEquals(id, authorId(id))
        assertEquals(id, authorId("https://www.xiaoheihe.cn/app/user/profile/$id/?from=share"))
        assertNull(authorId("https://www.xiaoheihe.cn.example.com/app/user/profile/$id"))
        assertNull(authorId("https://www.xiaoheihe.cn/app/topic/link/$id"))
        assertNull(topicId(id))
        assertEquals(id, topicId("topic:$id"))
        val result = unpackResponse(200, """{"status":"ok","result":{"account_detail":{"userid":30664023,"username":"测试作者"}}}""")
        assertEquals(id, parseAuthorProfile(result, id).externalId)
        assertFailsWith<HeiboxRequestFailed> { parseAuthorProfile(result, "30664024") }
    }

    @Test
    fun `author feed keeps original author posts and advances using the web cursor`() {
        val result = unpackResponse(200, """{
          "status":"ok","result":{"lastval":"page-2","moments":[
            {"linkid":"pinned","userid":30664023,"is_top_link":1,"create_at":1700000000},
            {"link":{"linkid":"original","userid":30664023,"create_at":1700000001,"modify_at":1790000000}},
            {"link":{"linkid":"other","userid":42,"create_at":1700000002}}
          ]}
        }""")
        val page = parseAuthorPosts(result, "30664023", HeiboxPageCursor())
        assertEquals(listOf("pinned", "original"), page.posts.map { it.id })
        assertTrue(page.posts[0].pinned)
        assertEquals(1_700_000_001L, page.posts[1].createdAt)
        assertEquals(HeiboxPageCursor(3, "page-2"), page.next)
        assertFailsWith<HeiboxRequestFailed> { parseAuthorPosts(result, "30664023", page.next!!) }
    }

    @Test
    fun `restore accepts fresh credentials only for the expected account`() {
        val session = HeiboxSession.fromHeader("pkey=original; heybox_id=1234; unrelated=value")
        val restored = unpackResponse(200, """{"status":"ok","result":{"pkey":"renewed","profile":{"heybox_id":1234,"username":"测试"}}}""")
        assertEquals("renewed", parseRestoredSession(restored, session).cookies["user_pkey"])
        val other = HeiboxSession.fromHeader("pkey=original; heybox_id=4321")
        assertFailsWith<HeiboxRequestFailed> { parseRestoredSession(restored, other) }
        assertFailsWith<IllegalArgumentException> { HeiboxSession.fromHeader("pkey=x\nother=y") }
    }

    @Test
    fun `distinguish explicit sign in status from generic response failures`() {
        assertFailsWith<HeiboxLoginRequired> { unpackResponse(200, """{"status":"relogin"}""") }
        assertFailsWith<HeiboxRequestFailed> { unpackResponse(200, """{"status":"failed","msg":"非法请求"}""") }
    }

    @Test
    fun `preserve publication time and pagination token`() {
        val result = unpackResponse(200, """{
          "status":"ok", "result": { "lastval":"next", "links":[
            {"linkid":"abcd","create_at":1700000000000,"modify_at":1700000999,"title":"新帖",
             "user":{"username":"作者"},"imgs":["https://imgheybox.max-c.com/1.jpg","https://example.com/2.jpg"]}
          ] }
        }""")
        val page = parsePostPage(result, HeiboxPageCursor())
        val post = page.posts.single()
        assertEquals(1_700_000_000L, post.createdAt)
        assertEquals(listOf("https://imgheybox.max-c.com/1.jpg"), post.images)
        assertEquals(HeiboxPageCursor(1, "next"), page.next)
    }

    @Test
    fun `strips android internal and external heibox cache paths without affecting normal text`() {
        val raw = listOf(
            "保留正文 /data/local/tmp/keep.txt",
            "/data/user/0/com.max.xiaoheihe/cache/1797142557826-1983670255.png",
            "file:///data/data/com.max.xiaoheihe/files/upload/img-1.webp",
            "/storage/emulated/0/Android/data/com.max.xiaoheihe/cache/optimizer_output/97da3faaa21021a0@1280.0x1280.0.jpeg",
            "/sdcard/Android/media/com.max.xiaoheihe/temp/photo.jpg",
        ).joinToString("\n")
        assertEquals("保留正文 /data/local/tmp/keep.txt", stripHeiboxAttachmentPaths(raw).trim())
    }
}
