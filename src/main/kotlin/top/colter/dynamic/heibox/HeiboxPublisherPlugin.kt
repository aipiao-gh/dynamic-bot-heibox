package top.colter.dynamic.heibox

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import top.colter.dynamic.core.config.ConfigApplyResult
import top.colter.dynamic.core.config.ConfigFieldSpec
import top.colter.dynamic.core.config.ConfigFieldType
import top.colter.dynamic.core.config.ConfigFormSpec
import top.colter.dynamic.core.config.ConfigNumberKind
import top.colter.dynamic.core.config.ConfigurablePlugin
import top.colter.dynamic.core.config.loadOrCreate
import top.colter.dynamic.core.data.MediaKind
import top.colter.dynamic.core.data.MediaRef
import top.colter.dynamic.core.data.PlatformCapability
import top.colter.dynamic.core.data.PlatformDescriptor
import top.colter.dynamic.core.data.PublisherInfo
import top.colter.dynamic.core.data.SourceUpdate
import top.colter.dynamic.core.data.SubscriptionEventKind
import top.colter.dynamic.core.event.SystemNotificationPublishRequest
import top.colter.dynamic.core.event.SystemNotificationSeverity
import top.colter.dynamic.core.link.LinkKinds
import top.colter.dynamic.core.link.LinkResolution
import top.colter.dynamic.core.link.LinkResolver
import top.colter.dynamic.core.link.ParsedLink
import top.colter.dynamic.core.plugin.MessageTemplateFieldDescriptor
import top.colter.dynamic.core.plugin.MessageTemplateFieldGroup
import top.colter.dynamic.core.plugin.MessageTemplateProvider
import top.colter.dynamic.core.plugin.MessageTemplateSlotDescriptor
import top.colter.dynamic.core.plugin.PluginContext
import top.colter.dynamic.core.plugin.TemplatePurposes
import top.colter.dynamic.core.plugin.TemplateTypes
import top.colter.dynamic.core.plugin.PublisherLatestUpdateProvider
import top.colter.dynamic.core.plugin.PublisherLatestUpdateRequest
import top.colter.dynamic.core.plugin.PublisherLatestUpdateResult
import top.colter.dynamic.core.plugin.PublisherLoginAccount
import top.colter.dynamic.core.plugin.PublisherLoginMethod
import top.colter.dynamic.core.plugin.PublisherLoginProvider
import top.colter.dynamic.core.plugin.PublisherLoginResult
import top.colter.dynamic.core.plugin.PublisherLoginStatus
import top.colter.dynamic.core.plugin.PublisherLookupPlugin
import top.colter.dynamic.core.plugin.PublisherQrLoginChallenge
import top.colter.dynamic.core.plugin.PublisherSourcePlugin
import top.colter.dynamic.core.task.TaskDefinition
import top.colter.dynamic.core.task.TaskSchedule
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds

public data class HeiboxConfig(
    val pollingEnabled: Boolean = true,
    val pollingIntervalSeconds: Int = 180,
    val maxPages: Int = 8,
    val sessionRestoreHours: Int = 24,
) {
    init {
        require(pollingIntervalSeconds in 60..3600) { "轮询间隔应在 60 到 3600 秒之间" }
        require(maxPages in 2..30) { "最大分页数应在 2 到 30 之间" }
        require(sessionRestoreHours in 6..72) { "会话恢复间隔应在 6 到 72 小时之间" }
    }
}

public class HeiboxPublisherPlugin : PublisherSourcePlugin, PublisherLookupPlugin, PublisherLoginProvider,
    PublisherLatestUpdateProvider, LinkResolver, MessageTemplateProvider, ConfigurablePlugin<HeiboxConfig> {
    override val platformId = HEIBOX_PLATFORM
    override val messageTemplates: List<MessageTemplateSlotDescriptor> = heiboxMessageTemplates()
    override val platformDescriptor = PlatformDescriptor.of(
        id = platformId.value,
        displayName = "小黑盒社区",
        homepageUri = HEIBOX_HOME,
        capabilities = setOf(PlatformCapability.PUBLISHER_SOURCE, PlatformCapability.LINK_RESOLVER),
    )
    override val supportedLoginMethods = setOf(PublisherLoginMethod.QR_CODE, PublisherLoginMethod.COOKIE)
    override val configId = "heibox-publisher"
    override val configName = "小黑盒社区"
    override val configClass = HeiboxConfig::class
    override val configFormSpec = ConfigFormSpec(configName, fields = listOf(
        ConfigFieldSpec(
            "pollingEnabled", "启用新帖轮询", ConfigFieldType.BOOLEAN,
            description = "定期检查已订阅作者和板块的新帖并自动推送。板块新帖需要登录小黑盒。",
            restartRequired = true,
        ),
        numberField(
            "pollingIntervalSeconds", "轮询间隔（秒）", 60, 3600,
            description = "每轮检查结束后等多久再开始下一轮。默认 180 秒。",
            restart = true,
        ),
        numberField(
            "maxPages", "每个发布者每轮最多读取页数", 2, 30,
            description = "每轮最多为每个作者或板块翻多少页。默认 8 页。",
        ),
        numberField(
            "sessionRestoreHours", "会话恢复间隔（小时）", 6, 72,
            description = "多久尝试恢复一次已保存的小黑盒登录会话。默认 24 小时。",
        ),
    ))

    private lateinit var context: PluginContext
    private lateinit var emojis: HeiboxEmojis
    private val catalogLock = Mutex()
    private val sessionLock = Mutex()
    private val qrJob = AtomicReference<Job?>()
    private val api = HeiboxApi()
    @Volatile private var running = false
    @Volatile private var config = HeiboxConfig()
    @Volatile private var session = HeiboxSession()
    private var cachedTopics: List<HeiboxTopic> = emptyList()
    private var catalogLoadedAt = 0L
    private var sessionAttemptAt = 0L

    override suspend fun onLoad(context: PluginContext) {
        this.context = context
        emojis = HeiboxEmojis(context.dataStore.dataDir.resolve("emoji"))
        config = context.configService.loadOrCreate(configId) { HeiboxConfig() }
        session = context.dataStore.loadOrCreate(SESSION_FILE) { HeiboxSession() }
    }

    override suspend fun onStart() {
        running = true
        if (config.pollingEnabled) context.taskScheduler.start(TaskDefinition(
            id = POLL_TASK,
            name = "小黑盒社区新帖",
            schedule = TaskSchedule.FixedDelay(config.pollingIntervalSeconds.seconds, runImmediately = true),
            retryBackoff = config.pollingIntervalSeconds.seconds,
            action = ::pollPublishers,
        ))
        context.taskScheduler.start(TaskDefinition(
            id = SESSION_TASK,
            name = "小黑盒会话恢复",
            schedule = TaskSchedule.FixedDelay(3600.seconds, runImmediately = true),
            retryBackoff = 3600.seconds,
            action = ::maintainSession,
        ))
        context.taskScheduler.start(TaskDefinition(
            id = EMOJI_TASK,
            name = "小黑盒表情同步",
            schedule = TaskSchedule.FixedDelay(86_400.seconds, runImmediately = true),
            retryBackoff = 3600.seconds,
            action = emojis::refresh,
        ))
    }

    override suspend fun onStop() {
        running = false
        qrJob.get()?.cancelAndJoin()
        context.taskScheduler.stop(POLL_TASK)
        context.taskScheduler.stop(SESSION_TASK)
        context.taskScheduler.stop(EMOJI_TASK)
    }

    override fun currentConfig(): HeiboxConfig = config

    @Synchronized
    override fun applyConfig(next: HeiboxConfig): ConfigApplyResult {
        val previous = config
        if (previous == next) return ConfigApplyResult(changed = false)
        context.configService.save(configId, next)
        config = next
        val restart = previous.pollingEnabled != next.pollingEnabled || previous.pollingIntervalSeconds != next.pollingIntervalSeconds
        return ConfigApplyResult(changed = true, restartRequired = restart, restartTargets = if (restart) listOf(context.pluginId) else emptyList())
    }

    override suspend fun fetchPublisherInfo(userId: String): PublisherInfo? = try {
        lookupPublisher(userId)
    } catch (error: HeiboxRequestFailed) {
        throw IllegalStateException(error.message, error)
    } catch (error: HeiboxLoginRequired) {
        throw IllegalStateException("小黑盒要求登录，请先在账号连接页登录", error)
    }

    private suspend fun lookupPublisher(input: String): PublisherInfo? {
        topicId(input)?.let { id -> return topicCatalog().firstOrNull { it.id == id }?.publisherInfo() }
        return authorId(input)?.let { api.authorProfile(it, connectedSession()) }
    }

    override fun matchesLink(inputUrl: String): Boolean = parseHeiboxLink(inputUrl) != null

    override suspend fun parseLink(inputUrl: String): ParsedLink? = parseHeiboxLink(inputUrl)

    override suspend fun resolveLink(parsedLink: ParsedLink): LinkResolution = resolveHeiboxLink(api, parsedLink, connectedSession(), emojis)

    override suspend fun searchPublisherInfo(query: String, limit: Int): List<PublisherInfo> {
        val needle = query.trim()
        if (needle.isEmpty() || limit <= 0) return emptyList()
        if (topicId(needle) != null || authorId(needle) != null) return listOfNotNull(fetchPublisherInfo(needle))

        var catalogError: HeiboxRequestFailed? = null
        val topics = try {
            topicCatalog().filter { it.name.contains(needle, ignoreCase = true) }.map(HeiboxTopic::publisherInfo)
        } catch (error: HeiboxRequestFailed) {
            catalogError = error
            emptyList()
        }
        val authors = try {
            api.searchAuthors(needle, limit, connectedSession())
        } catch (error: HeiboxLoginRequired) {
            if (topics.isEmpty()) throw IllegalStateException("小黑盒要求登录后搜索昵称，也可以用 UID 或个人主页链接", error)
            emptyList()
        } catch (error: HeiboxRequestFailed) {
            if (topics.isEmpty()) throw IllegalStateException("${error.message}。可尝试使用 UID 或个人主页链接", error)
            emptyList()
        }
        if (topics.isEmpty() && authors.isEmpty() && catalogError != null) {
            throw IllegalStateException(catalogError.message, catalogError)
        }
        return (topics + authors).sortedWith(
            compareByDescending<PublisherInfo> { it.name == needle }
                .thenByDescending { it.name.equals(needle, ignoreCase = true) },
        ).take(limit)
    }

    override suspend fun fetchLatestPublisherUpdate(request: PublisherLatestUpdateRequest): PublisherLatestUpdateResult = try {
        val publisher = lookupPublisher(request.publisherInput)
        if (publisher == null) {
            PublisherLatestUpdateResult.Empty("未找到该小黑盒发布者，请使用个人主页、UID 或 topic:板块ID")
        } else {
            val activeSession = connectedSession()
            val posts = publisherPosts(publisher.externalId, HeiboxPageCursor(), activeSession).posts
            val latest = posts.maxByOrNull { it.createdAt }
            if (latest == null) PublisherLatestUpdateResult.Empty("小黑盒发布者暂无公开帖子")
            else PublisherLatestUpdateResult.Found(preparePostUpdate(latest, publisher, activeSession))
        }
    } catch (error: HeiboxRequestFailed) {
        PublisherLatestUpdateResult.Failed(error.message.orEmpty())
    } catch (error: HeiboxLoginRequired) {
        PublisherLatestUpdateResult.Failed(error.message.orEmpty())
    }

    override suspend fun checkLoginState(): PublisherLoginResult = sessionLock.withLock {
        val previous = session
        when {
            previous.expired -> PublisherLoginResult(PublisherLoginStatus.EXPIRED, "小黑盒会话已失效，请重新扫码或导入 Cookie")
            previous.cookies.isEmpty() -> PublisherLoginResult(PublisherLoginStatus.FAILED, "尚未连接小黑盒账号")
            else -> verifySession(previous, replacing = false)
        }
    }

    override suspend fun loginByCookie(cookie: String): PublisherLoginResult = sessionLock.withLock {
        val candidate = try {
            HeiboxSession.fromHeader(cookie)
        } catch (error: IllegalArgumentException) {
            return@withLock PublisherLoginResult(PublisherLoginStatus.FAILED, error.message ?: "Cookie 格式无效")
        }
        verifySession(candidate, replacing = true)
    }

    override suspend fun loginByQrCode(
        onQrCode: suspend (PublisherQrLoginChallenge) -> Unit,
        onStatusChanged: suspend (PublisherLoginResult) -> Unit,
    ): PublisherLoginResult = coroutineScope {
        val job = currentCoroutineContext().job
        if (!qrJob.compareAndSet(null, job)) {
            return@coroutineScope PublisherLoginResult(PublisherLoginStatus.FAILED, "已有小黑盒二维码，取消后可重新获取")
        }
        try {
            if (!running) return@coroutineScope PublisherLoginResult(PublisherLoginStatus.CANCELED, "小黑盒插件已停止")
            HeiboxQrLogin(api.newQrClient()).run(onQrCode, onStatusChanged) { connected ->
                sessionLock.withLock {
                    currentCoroutineContext().ensureActive()
                    recordConnectedSession(connected)
                }
            }
        } catch (error: HeiboxLoginRequired) {
            PublisherLoginResult(PublisherLoginStatus.EXPIRED, "小黑盒扫码会话已失效，请重新获取二维码")
        } catch (error: HeiboxRequestFailed) {
            PublisherLoginResult(PublisherLoginStatus.FAILED, error.message.orEmpty())
        } catch (error: IllegalArgumentException) {
            PublisherLoginResult(PublisherLoginStatus.FAILED, "小黑盒返回的数据格式无效，请重新扫码或导入 Cookie")
        } finally {
            qrJob.compareAndSet(job, null)
        }
    }

    private suspend fun verifySession(candidate: HeiboxSession, replacing: Boolean): PublisherLoginResult = try {
        recordConnectedSession(api.restore(candidate))
    } catch (error: HeiboxLoginRequired) {
        if (!replacing) {
            saveSession(candidate.expiredSession())
            context.notificationPublisher.publish(SystemNotificationPublishRequest(
                type = "heibox.session.expired",
                severity = SystemNotificationSeverity.WARN,
                title = "小黑盒会话已失效",
                content = "请在账号连接页重新扫码或导入 Cookie。已有订阅和轮询游标会保留。",
                dedupeKey = "heibox:${candidate.userId}",
            ))
        }
        PublisherLoginResult(PublisherLoginStatus.EXPIRED, error.message.orEmpty())
    } catch (error: HeiboxRequestFailed) {
        PublisherLoginResult(PublisherLoginStatus.FAILED, error.message.orEmpty())
    }

    private fun recordConnectedSession(connected: HeiboxSession): PublisherLoginResult {
        saveSession(connected)
        sessionAttemptAt = connected.restoredAt
        return PublisherLoginResult(
            status = PublisherLoginStatus.SUCCESS,
            message = "小黑盒账号已连接",
            account = PublisherLoginAccount(
                connected.userId,
                connected.name,
                connected.avatar.takeIf(String::isNotBlank)?.let { MediaRef(it, MediaKind.AVATAR) },
            ),
        )
    }

    private suspend fun maintainSession() = sessionLock.withLock {
        val previous = session
        val now = Instant.now().epochSecond
        if (previous.cookies.isEmpty() || now - previous.restoredAt < config.sessionRestoreHours * 3600L ||
            now - sessionAttemptAt < 3600L
        ) return@withLock
        sessionAttemptAt = now
        val result = verifySession(previous, replacing = false)
        if (result.status == PublisherLoginStatus.FAILED) throw HeiboxRequestFailed(result.message)
    }

    private fun saveSession(value: HeiboxSession) {
        context.dataStore.save(SESSION_FILE, value)
        session = value
    }

    private fun connectedSession(): HeiboxSession? = session.takeIf { it.cookies.isNotEmpty() }

    private suspend fun topicCatalog(): List<HeiboxTopic> = catalogLock.withLock {
        val now = Instant.now().epochSecond
        if (cachedTopics.isEmpty() || now - catalogLoadedAt >= 1800) {
            cachedTopics = api.topics()
            catalogLoadedAt = now
        }
        cachedTopics
    }

    private suspend fun publisherPosts(externalId: String, page: HeiboxPageCursor, session: HeiboxSession?): HeiboxPostPage {
        topicId(externalId)?.let { id ->
            return api.topicPosts(id, page, session ?: throw HeiboxLoginRequired("请先在账号连接页登录小黑盒"))
        }
        val id = authorId(externalId) ?: throw HeiboxRequestFailed("小黑盒发布者 ID 格式无效")
        return api.authorPosts(id, page, session)
    }

    private suspend fun preparePostUpdate(post: HeiboxPost, publisher: PublisherInfo, session: HeiboxSession?): SourceUpdate {
        val base = post.toUpdate(publisher)
        val detailId = post.shareUrl?.let(::parseHeiboxLink)?.takeIf { it.kind == LinkKinds.DYNAMIC }?.targetId
        val articlePayload = if (detailId != null) {
            try {
                parseArticlePayloadFromDetail(api.postDetail(detailId, session), authorPrefix = post.author?.let { "作者 $it" })
            } catch (_: HeiboxRequestFailed) {
                null
            } catch (_: HeiboxLoginRequired) {
                null
            }
        } else null
        return emojis.apply(if (articlePayload != null) base.copy(payload = articlePayload) else base)
    }

    private suspend fun pollPublishers() {
        if (!config.pollingEnabled) return
        val sources = context.subscriptionQueryService.findActivePublishersWithSubscribersBySourcePlatform(platformId.value)
        val errors = mutableListOf<String>()
        var checkedSession = false
        for (source in sources) {
            if (source.subscriptions.none { SubscriptionEventKind.DYNAMIC in it.subscription.policy.enabledEvents }) continue
            val activeSession = connectedSession()
            val poller = HeiboxPoller(
                sourceKey = context.pluginId,
                store = context.sourceStateStore,
                prepareUpdate = { post, info -> preparePostUpdate(post, info, activeSession) },
                updatePublisher = context.sourceUpdatePublisher,
            )
            try {
                poller.poll(source.publisher, config.maxPages) { cursor ->
                    publisherPosts(source.publisher.externalId, cursor, activeSession)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: HeiboxLoginRequired) {
                if (!checkedSession && activeSession === session) {
                    checkedSession = true
                    checkLoginState()
                }
                errors.add("${source.publisher.name}：${error.message}")
            } catch (error: HeiboxRequestFailed) {
                errors.add("${source.publisher.name}：${error.message}")
            }
        }
        if (errors.isNotEmpty()) throw HeiboxRequestFailed(errors.take(3).joinToString("；"))
    }

    private companion object {
        const val POLL_TASK = "topic-posts"
        const val SESSION_TASK = "restore-session"
        const val EMOJI_TASK = "sync-emojis"
        const val SESSION_FILE = "session"

        fun numberField(
            path: String, label: String, min: Long, max: Long, description: String, restart: Boolean = false,
        ) = ConfigFieldSpec(
            path, label, ConfigFieldType.NUMBER, description = description,
            min = min, max = max, numberKind = ConfigNumberKind.INTEGER,
            restartRequired = restart,
        )

        fun heiboxMessageTemplates(): List<MessageTemplateSlotDescriptor> {
            val common = listOf("name", "uid", "id", "link", "url")
            val postFields = common + listOf("draw", "did", "title", "time", "content", "images", "links")
            return listOf(
                MessageTemplateSlotDescriptor(
                    purpose = TemplatePurposes.SUBSCRIPTION,
                    type = TemplateTypes.DYNAMIC,
                    label = "帖子",
                    description = "订阅作者或板块发布新帖时使用",
                    defaultTemplate = "{draw}\n{name}@帖子\n{link}",
                    fields = postFields + "atAll",
                    allowMentionAll = true,
                ),
                MessageTemplateSlotDescriptor(
                    purpose = TemplatePurposes.LINK_PARSING,
                    type = TemplateTypes.DYNAMIC,
                    label = "帖子",
                    description = "解析小黑盒帖子或文章链接时使用",
                    defaultTemplate = "{draw}",
                    fields = postFields,
                    allowMentionAll = false,
                ),
                MessageTemplateSlotDescriptor(
                    purpose = TemplatePurposes.LINK_PARSING,
                    type = TemplateTypes.USER,
                    label = "用户",
                    description = "解析小黑盒用户主页链接时使用",
                    defaultTemplate = "{draw}",
                    fields = common + listOf("draw", "cover", "title", "content"),
                    allowMentionAll = false,
                ),
                MessageTemplateSlotDescriptor(
                    purpose = TemplatePurposes.LINK_PARSING,
                    type = HEIBOX_GAME_LINK_KIND,
                    label = "游戏",
                    description = "解析小黑盒 PC / 主机 / 手游详情页链接时使用",
                    defaultTemplate = "{draw}",
                    fields = listOf("draw", "cover", "title", "content", "name", "id", "link", "url"),
                    extraFields = listOf(
                        MessageTemplateFieldDescriptor("englishName", "英文名", MessageTemplateFieldGroup.CONTENT, "游戏英文或副标题", "Deep Rock Galactic"),
                        MessageTemplateFieldDescriptor("score", "评分", MessageTemplateFieldGroup.STATS, "小黑盒评分", "9.6"),
                        MessageTemplateFieldDescriptor("scoreCount", "评分人数", MessageTemplateFieldGroup.STATS, "评分人数", "10181"),
                        MessageTemplateFieldDescriptor("price", "现价", MessageTemplateFieldGroup.STATS, "当前售价或免费", "￥32.4"),
                        MessageTemplateFieldDescriptor("originalPrice", "原价", MessageTemplateFieldGroup.STATS, "折扣前原价", "￥108"),
                        MessageTemplateFieldDescriptor("discount", "折扣", MessageTemplateFieldGroup.STATS, "折扣力度", "-70%"),
                        MessageTemplateFieldDescriptor("lowestPrice", "史低状态", MessageTemplateFieldGroup.STATS, "新史低 / 平史低 / 史低价", "史低￥27"),
                        MessageTemplateFieldDescriptor("priceDetail", "完整价格", MessageTemplateFieldGroup.CONTENT, "包含原价、折扣、史低与券后的完整价格文本", "￥32.4（原价 ￥108，-70%） · 史低￥27"),
                        MessageTemplateFieldDescriptor("favorRate", "好评率", MessageTemplateFieldGroup.STATS, "全语言好评率", "97%"),
                        MessageTemplateFieldDescriptor("releaseDate", "发售日期", MessageTemplateFieldGroup.CONTENT, "发售日期", "2020年05月13日"),
                        MessageTemplateFieldDescriptor("developer", "开发商", MessageTemplateFieldGroup.IDENTITY, "开发商", "Ghost Ship Games"),
                        MessageTemplateFieldDescriptor("publisher", "发行商", MessageTemplateFieldGroup.IDENTITY, "发行商", "Coffee Stain"),
                        MessageTemplateFieldDescriptor("platforms", "平台", MessageTemplateFieldGroup.CONTENT, "支持的平台", "Steam / Xbox / PS4"),
                        MessageTemplateFieldDescriptor("tags", "标签", MessageTemplateFieldGroup.CONTENT, "游戏标签列表", "中文 · 合作 · 射击"),
                        MessageTemplateFieldDescriptor("intro", "简介", MessageTemplateFieldGroup.CONTENT, "游戏简介", "《深岩银河》是一款多人合作第一人称射击游戏。"),
                    ),
                    sampleValues = mapOf(
                        "title" to "深岩银河",
                        "name" to "深岩银河",
                        "id" to "548430",
                        "link" to "https://www.xiaoheihe.cn/app/topic/game/pc/548430",
                        "url" to "https://www.xiaoheihe.cn/app/topic/game/pc/548430",
                        "draw" to "【游戏详情卡片】",
                    ),
                    allowMentionAll = false,
                ),
            )
        }
    }
}
