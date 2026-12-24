package top.colter.dynamic.heibox

import kotlinx.coroutines.future.await
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import top.colter.dynamic.core.data.PublisherInfo
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID

internal const val HEIBOX_HOME = "https://www.xiaoheihe.cn/app/bbs/home"
private const val API_ORIGIN = "https://api.xiaoheihe.cn"

internal class HeiboxLoginRequired(message: String = "小黑盒会话已失效，请重新登录") : Exception(message)
internal open class HeiboxRequestFailed(message: String) : Exception(message)
internal class HeiboxNetworkFailed(message: String) : HeiboxRequestFailed(message)

internal class HeiboxApi(
    private val client: HttpClient = newHeiboxHttpClient(),
) {
    private val guestDeviceId = UUID.randomUUID().toString().replace("-", "")

    suspend fun topics(): List<HeiboxTopic> = parseTopics(get("/bbs/app/topic/categories", signed = false))

    suspend fun restore(session: HeiboxSession): HeiboxSession =
        parseRestoredSession(get("/account/restore_login", session = session), session)

    suspend fun postDetail(postId: String, session: HeiboxSession?): JsonObject = get(
        "/bbs/app/link/tree/v2",
        authorParams(session) + mapOf(
            "link_id" to postId,
            "is_first" to "1",
            "page" to "1",
            "index" to "1",
            "limit" to "1",
            "owner_only" to "0",
        ),
        session,
    )

    suspend fun gameDetail(gameType: String, appId: String, session: HeiboxSession?): JsonObject {
        val normalizedType = gameType.lowercase()
        val (path, params) = when (normalizedType) {
            "console", "switch", "ns", "ps", "ps4", "ps5", "psn", "xbox" ->
                "/game/console/get_game_detail/" to mapOf("appid" to appId, "platf" to normalizedType)
            "mobile", "ios", "android" ->
                "/game/mobile/get_game_detail/" to mapOf("appid" to appId, "platf" to normalizedType)
            else ->
                "/game/get_game_detail/" to mapOf("appid" to appId, "steam_appid" to appId)
        }
        return get(path, authorParams(session) + params, session)
    }

    suspend fun authorProfile(userId: String, session: HeiboxSession?): PublisherInfo? {
        val path = "/bbs/app/profile/user/profile"
        val envelope = request(client, buildUri(path, authorParams(session) + ("userid" to userId), session, signed = true), session)
        if (envelope.string("status") == "failed" && envelope.string("msg") in absentAuthorMessages) return null
        return parseAuthorProfile(requireHeiboxResult(envelope), userId)
    }

    suspend fun authorPosts(userId: String, page: HeiboxPageCursor, session: HeiboxSession?): HeiboxPostPage {
        val params = authorParams(session) + mapOf("userid" to userId, "list_type" to "moment", "dw" to "720", "lastval" to page.token)
        return parseAuthorPosts(get("/bbs/app/profile/events", params, session), userId, page)
    }

    suspend fun searchAuthors(query: String, limit: Int, session: HeiboxSession?): List<PublisherInfo> {
        val params = authorParams(session) + mapOf(
            "q" to query,
            "search_type" to "user",
            "is_pull_down" to "0",
            "offset" to "0",
            "limit" to limit.coerceIn(1, 30).toString(),
            "dw" to "628",
        )
        return parseAuthorSearch(get("/bbs/app/api/general/search/v1", params, session))
    }

    private fun authorParams(session: HeiboxSession?) = mapOf(
        "app" to "heybox",
        "x_client_type" to "weboutapp",
        "web_version" to "3.0",
        "device_id" to (session?.deviceId?.ifBlank { guestDeviceId } ?: guestDeviceId),
    )

    fun newQrClient(): HeiboxQrClient {
        val cookieManager = CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER)
        val qrHttpClient = newHeiboxHttpClient(cookieManager)
        val deviceId = UUID.randomUUID().toString().replace("-", "")
        return object : HeiboxQrClient {
            override suspend fun create(): HeiboxQrChallenge {
                val response = request(
                    client = qrHttpClient,
                    uri = heiboxUri("/account/get_qrcode_url/", mapOf("app" to "web")),
                    timeout = Duration.ofSeconds(8),
                )
                return parseQrChallenge(requireHeiboxResult(response), Instant.now().epochSecond)
            }

            override suspend fun poll(challenge: HeiboxQrChallenge): HeiboxQrState {
                val response = request(
                    client = qrHttpClient,
                    uri = heiboxUri("/account/qr_state/", mapOf("qr" to challenge.token, "app" to "web")),
                    timeout = Duration.ofSeconds(8),
                )
                return parseQrState(response)
            }

            override suspend fun complete(result: JsonObject): HeiboxSession {
                val cookies = cookieManager.cookieStore.get(URI.create(API_ORIGIN))
                    .filterNot { it.hasExpired() }.associate { it.name to it.value }
                val key = result.string("pkey", "user_pkey") ?: cookies["user_pkey"] ?: cookies["pkey"]
                    ?: throw HeiboxRequestFailed("小黑盒未返回登录凭证，请重试或使用 Cookie 登录")
                val candidate = HeiboxSession.fromCookies(cookies + ("user_pkey" to key), deviceId)
                val profile = result.obj("profile")?.string("heybox_id", "userid", "user_id")
                    ?: result.obj("account_detail")?.string("userid", "heybox_id", "user_id")
                return if (profile == null) restore(candidate)
                else parseRestoredSession(JsonObject(result + ("pkey" to JsonPrimitive(key))), candidate)
            }
        }
    }

    suspend fun topicPosts(topicId: String, page: HeiboxPageCursor, session: HeiboxSession): HeiboxPostPage {
        val params = mapOf(
            "topic_id" to topicId,
            "offset" to page.offset.toString(),
            "limit" to "20",
            "lastval" to page.token,
            "dw" to "720",
        )
        return parsePostPage(get("/bbs/app/topic/feeds", params, session), page)
    }

    private suspend fun get(
        path: String,
        params: Map<String, String> = emptyMap(),
        session: HeiboxSession? = null,
        signed: Boolean = true,
    ): JsonObject = requireHeiboxResult(request(client, buildUri(path, params, session, signed), session))

    private suspend fun request(
        client: HttpClient,
        uri: URI,
        session: HeiboxSession? = null,
        timeout: Duration = Duration.ofSeconds(20),
    ): JsonObject {
        val request = HttpRequest.newBuilder(uri)
            .timeout(timeout)
            .header("Accept", "application/json")
            .header("User-Agent", "dynamic-bot-heibox/0.3.0")
            .header("Origin", "https://www.xiaoheihe.cn")
            .header("Referer", "https://www.xiaoheihe.cn/")
        session?.let { request.header("Cookie", it.cookieHeader()) }
        val response = try {
            client.sendAsync(request.GET().build(), HttpResponse.BodyHandlers.ofString()).await()
        } catch (error: java.io.IOException) {
            throw HeiboxNetworkFailed("小黑盒网络请求失败（${error.javaClass.simpleName}）")
        }
        return unpackHeiboxEnvelope(response.statusCode(), response.body())
    }

    private fun buildUri(path: String, params: Map<String, String>, session: HeiboxSession?, signed: Boolean): URI {
        if (!signed) return heiboxUri(path, params)
        val timestamp = Instant.now().epochSecond
        val nonce = UUID.randomUUID().toString().replace("-", "").uppercase()
        val query = buildMap {
            put("os_type", "web")
            put("app", "web")
            put("client_type", "web")
            put("version", "999.0.4")
            put("web_version", "2.5")
            put("x_client_type", "web")
            put("x_app", "heybox_website")
            put("x_os_type", "Windows")
            put("device_info", "Chrome")
            put("_notip", "true")
            session?.userId?.takeIf(String::isNotBlank)?.let { put("heybox_id", it) }
            session?.deviceId?.takeIf(String::isNotBlank)?.let { put("device_id", it) }
            putAll(params)
            put("_time", timestamp.toString())
            put("nonce", nonce)
            put("hkey", HeiboxReadSignature.sign(path, timestamp, nonce))
        }
        return heiboxUri(path, query)
    }
}

private val absentAuthorMessages = setOf("用户不存在", "该用户不存在", "用户不存在或已注销", "该用户已注销")

internal fun newHeiboxHttpClient(cookieManager: CookieManager? = null): HttpClient =
    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).apply {
        cookieManager?.let(::cookieHandler)
    }.build()

private fun heiboxUri(path: String, params: Map<String, String>): URI {
    val query = params.entries.joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, Charsets.UTF_8)}" }
    return URI.create("$API_ORIGIN$path" + if (query.isEmpty()) "" else "?$query")
}

internal fun unpackResponse(status: Int, body: String): JsonObject =
    requireHeiboxResult(unpackHeiboxEnvelope(status, body))

private fun unpackHeiboxEnvelope(status: Int, body: String): JsonObject {
    if (status == 401) throw HeiboxLoginRequired()
    if (status == 429) throw HeiboxRequestFailed("小黑盒请求受限，请稍后再试")
    if (status !in 200..299) throw HeiboxRequestFailed("小黑盒返回 HTTP $status")
    return try {
        Json.parseToJsonElement(body) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    } ?: throw HeiboxRequestFailed("小黑盒未返回有效的 JSON 数据")
}

private fun requireHeiboxResult(envelope: JsonObject): JsonObject {
    when (envelope.string("status")?.lowercase()) {
        "login", "relogin", "need_google_check" -> throw HeiboxLoginRequired()
        "show_captcha" -> throw HeiboxRequestFailed("小黑盒要求在网页完成验证，当前请求受限")
        "ok" -> return envelope.obj("result", "data") ?: throw HeiboxRequestFailed("小黑盒响应缺少结果")
        else -> throw HeiboxRequestFailed("小黑盒拒绝了请求，请检查账号状态或稍后再试")
    }
}
