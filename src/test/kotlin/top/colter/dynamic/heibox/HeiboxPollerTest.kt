package top.colter.dynamic.heibox

import kotlinx.coroutines.runBlocking
import top.colter.dynamic.core.data.Publisher
import top.colter.dynamic.core.data.PublisherLiveStatus
import top.colter.dynamic.core.data.SourceCursor
import top.colter.dynamic.core.data.SourceEventType
import top.colter.dynamic.core.event.SourceUpdatePublishResult
import top.colter.dynamic.core.plugin.SourceStateStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class HeiboxPollerTest {
    private val info = HeiboxTopic("43", "CS2", "").publisherInfo()
    private val publisher = Publisher(1, info.key, info.name, avatar = info.avatar, createTime = 0, createUser = 0)
    private val store = CursorStore()

    @Test
    fun `first read records a baseline without publishing existing posts`() = runBlocking {
        val poller = HeiboxPoller("heibox-publisher", store) { error("unexpected publish") }
        poller.poll(publisher, 2) { HeiboxPostPage(listOf(post("old", 10)), null) }
        assertNotNull(store.cursor)
        assertEquals("baseline", store.cursor?.lastSeenUpdateKey)
    }

    @Test
    fun `publish oldest first and leave failed item retryable even at same timestamp`() = runBlocking {
        store.ensureCursorBaseline(1, "heibox-publisher", HEIBOX_EVENT, 10)
        val submitted = mutableListOf<String>()
        var fail = true
        val poller = HeiboxPoller("heibox-publisher", store) { request ->
            val id = request.update.key.externalId
            submitted.add(id)
            if (id == "b" && fail) SourceUpdatePublishResult.failed("失败") else SourceUpdatePublishResult.enqueued(1)
        }
        val fetch: suspend (HeiboxPageCursor) -> HeiboxPostPage = { page ->
            if (page.offset == 0) HeiboxPostPage(listOf(post("b", 11), post("pinned", 1, pinned = true)), HeiboxPageCursor(2))
            else HeiboxPostPage(listOf(post("a", 11), post("old", 9)), null)
        }
        assertFailsWith<HeiboxRequestFailed> { poller.poll(publisher, 2, fetch) }
        assertEquals("a", store.cursor?.lastSeenUpdateKey)
        fail = false
        poller.poll(publisher, 2, fetch)
        assertEquals(listOf("a", "b", "b"), submitted)
        assertEquals("b", store.cursor?.lastSeenUpdateKey)
    }

    @Test
    fun `pagination cap preserves the old cursor`() = runBlocking {
        store.ensureCursorBaseline(1, "heibox-publisher", HEIBOX_EVENT, 10)
        val poller = HeiboxPoller("heibox-publisher", store) { error("unexpected publish before reading the full range") }
        assertFailsWith<HeiboxRequestFailed> {
            poller.poll(publisher, 2) { HeiboxPostPage(listOf(post("new", 12)), HeiboxPageCursor(it.offset + 1)) }
        }
        assertEquals("baseline", store.cursor?.lastSeenUpdateKey)
    }

    private fun post(id: String, time: Long, pinned: Boolean = false): HeiboxPost =
        HeiboxPost(id, time, id, null, null, emptyList(), pinned)

    private class CursorStore : SourceStateStore {
        var cursor: SourceCursor? = null

        override fun findCursor(publisherId: Int, sourceKey: String, eventType: SourceEventType) = cursor

        override fun ensureCursorBaseline(publisherId: Int, sourceKey: String, eventType: SourceEventType, timestamp: Long): SourceCursor =
            cursor ?: markCursorSeen(publisherId, sourceKey, eventType, "baseline", timestamp)

        override fun markCursorSeen(publisherId: Int, sourceKey: String, eventType: SourceEventType, updateKey: String, timestamp: Long): SourceCursor =
            SourceCursor(publisherId, sourceKey, eventType, updateKey, timestamp, cursor?.recentUpdateKeys.orEmpty() + updateKey)
                .also { cursor = it }

        override fun findLatestLiveStatus(publisherId: Int): PublisherLiveStatus? = error("unused")
        override fun saveLiveStatus(state: PublisherLiveStatus): PublisherLiveStatus = error("unused")
    }
}
