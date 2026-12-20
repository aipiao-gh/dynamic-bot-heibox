package top.colter.dynamic.heibox

import top.colter.dynamic.core.data.Publisher
import top.colter.dynamic.core.data.PublisherInfo
import top.colter.dynamic.core.data.SourceUpdate
import top.colter.dynamic.core.event.SourceUpdatePublishRequest
import top.colter.dynamic.core.event.SourceUpdatePublisher
import top.colter.dynamic.core.plugin.SourceStateStore
import java.time.Instant

internal class HeiboxPoller(
    private val sourceKey: String,
    private val store: SourceStateStore,
    private val prepareUpdate: suspend (HeiboxPost, PublisherInfo) -> SourceUpdate = { post, info -> post.toUpdate(info) },
    private val updatePublisher: SourceUpdatePublisher,
) {
    suspend fun poll(publisher: Publisher, maxPages: Int, fetch: suspend (HeiboxPageCursor) -> HeiboxPostPage) {
        val cursor = store.findCursor(publisher.id, sourceKey, HEIBOX_EVENT)
        val firstReadAt = Instant.now().epochSecond
        var page = fetch(HeiboxPageCursor())
        if (cursor == null) {
            store.ensureCursorBaseline(publisher.id, sourceKey, HEIBOX_EVENT, firstReadAt)
            return
        }

        val watermark = cursor.lastSeenAtEpochSeconds
        val seenIds = (cursor.recentUpdateKeys + cursor.lastSeenUpdateKey).toSet()
        val candidates = linkedMapOf<String, HeiboxPost>()
        var nextPageCount = 1
        while (true) {
            for (post in page.posts) {
                if (post.createdAt >= watermark && post.id !in seenIds) candidates.putIfAbsent(post.id, post)
            }
            val next = page.next ?: break
            // 置顶帖可能远早于游标。仅用正常时间流确认已经读过水位。
            val regular = page.posts.filterNot { it.pinned }
            if (regular.isNotEmpty() && regular.all { it.createdAt < watermark }) break
            if (nextPageCount >= maxPages) throw HeiboxRequestFailed("发布者 ${publisher.name} 未读完游标后的帖子，请提高最大分页数")
            page = fetch(next)
            nextPageCount++
        }

        for (post in candidates.values.sortedWith(compareBy(HeiboxPost::createdAt, HeiboxPost::id))) {
            val result = updatePublisher.publish(
                SourceUpdatePublishRequest(sourcePlugin = sourceKey, update = prepareUpdate(post, publisher.toInfo())),
            )
            if (!result.accepted) throw HeiboxRequestFailed("发布者 ${publisher.name} 的帖子投递未被主程序接收")
            store.markCursorSeen(publisher.id, sourceKey, HEIBOX_EVENT, post.id, post.createdAt)
        }
    }
}
