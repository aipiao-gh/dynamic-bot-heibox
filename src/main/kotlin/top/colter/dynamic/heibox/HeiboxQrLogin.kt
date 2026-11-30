package top.colter.dynamic.heibox

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import top.colter.dynamic.core.plugin.PublisherLoginResult
import top.colter.dynamic.core.plugin.PublisherLoginStatus
import top.colter.dynamic.core.plugin.PublisherQrLoginChallenge
import java.net.URI
import java.net.URLDecoder
import java.time.Instant

internal class HeiboxQrChallenge(val url: String, val token: String, val expiresAt: Long)

internal sealed interface HeiboxQrState {
    data object Waiting : HeiboxQrState
    data object Scanned : HeiboxQrState
    data object Canceled : HeiboxQrState
    data object Expired : HeiboxQrState
    data object NeedsVerification : HeiboxQrState
    class Confirmed(val result: JsonObject) : HeiboxQrState
}

internal interface HeiboxQrClient {
    suspend fun create(): HeiboxQrChallenge
    suspend fun poll(challenge: HeiboxQrChallenge): HeiboxQrState
    suspend fun complete(result: JsonObject): HeiboxSession
}

internal class HeiboxQrLogin(private val client: HeiboxQrClient) {
    suspend fun run(
        onQrCode: suspend (PublisherQrLoginChallenge) -> Unit,
        onStatusChanged: suspend (PublisherLoginResult) -> Unit,
        onConnected: suspend (HeiboxSession) -> PublisherLoginResult,
    ): PublisherLoginResult {
        val challenge = client.create()
        val remaining = challenge.expiresAt - Instant.now().epochSecond
        if (remaining <= 0) return expired()
        onQrCode(PublisherQrLoginChallenge(
            qrContent = challenge.url,
            expiresAtEpochSeconds = challenge.expiresAt,
            message = "等待小黑盒 App 扫码",
            instruction = "使用小黑盒 App 扫描二维码，并在手机端确认登录。",
            statusPollIntervalMillis = POLL_MILLIS,
        ))
        val state = withTimeoutOrNull(remaining * 1000L) { awaitConfirmation(challenge, onStatusChanged) }
        return when (state) {
            is HeiboxQrState.Confirmed -> {
                val session = client.complete(state.result)
                currentCoroutineContext().ensureActive()
                onConnected(session)
            }
            HeiboxQrState.Canceled -> PublisherLoginResult(PublisherLoginStatus.CANCELED, "已在小黑盒 App 取消登录")
            HeiboxQrState.NeedsVerification -> PublisherLoginResult(
                PublisherLoginStatus.FAILED,
                "小黑盒要求额外身份验证，请在官网完成后使用 Cookie 登录",
            )
            else -> expired()
        }
    }

    private suspend fun awaitConfirmation(
        challenge: HeiboxQrChallenge,
        onStatusChanged: suspend (PublisherLoginResult) -> Unit,
    ): HeiboxQrState {
        var scanned = false
        var networkFailures = 0
        while (Instant.now().epochSecond < challenge.expiresAt) {
            val state = try {
                client.poll(challenge).also { networkFailures = 0 }
            } catch (error: HeiboxNetworkFailed) {
                if (++networkFailures >= 3) throw error
                delay(POLL_MILLIS)
                continue
            }
            when (state) {
                HeiboxQrState.Waiting -> Unit
                HeiboxQrState.Scanned -> if (!scanned) {
                    onStatusChanged(PublisherLoginResult(PublisherLoginStatus.PENDING, "已扫码，请在手机端确认"))
                    scanned = true
                }
                else -> return state
            }
            delay(POLL_MILLIS)
        }
        return HeiboxQrState.Expired
    }

    private fun expired() = PublisherLoginResult(PublisherLoginStatus.EXPIRED, "小黑盒二维码已过期，请重新获取")

    private companion object {
        const val POLL_MILLIS = 1500L
    }
}

internal fun parseQrChallenge(result: JsonObject, now: Long): HeiboxQrChallenge {
    val url = result.string("qr_url")?.takeIf { it.length <= 4096 }
        ?: throw HeiboxRequestFailed("小黑盒未返回二维码链接")
    val uri = try {
        URI(url)
    } catch (_: java.net.URISyntaxException) {
        throw HeiboxRequestFailed("小黑盒二维码链接格式错误")
    }
    if (uri.scheme != "https" || uri.host != "api.xiaoheihe.cn" || uri.port !in setOf(-1, 443) ||
        uri.userInfo != null || uri.fragment != null || uri.path != "/account/qr_login/"
    ) throw HeiboxRequestFailed("小黑盒返回了无效的二维码链接")
    val rawToken = uri.rawQuery.orEmpty().split('&').filter { it.startsWith("qr=") }.singleOrNull()?.substringAfter('=')
    val token = rawToken?.let { URLDecoder.decode(it, Charsets.UTF_8) }
        ?.takeIf { it.isNotBlank() && it.length <= 2048 && it.none(Char::isISOControl) }
        ?: throw HeiboxRequestFailed("小黑盒二维码缺少有效的验证参数")
    val ttl = result.string("expire")?.toLongOrNull()?.takeIf { it in 1..600 } ?: 120L
    return HeiboxQrChallenge(url, token, now + ttl)
}

internal fun parseQrState(response: JsonObject): HeiboxQrState {
    when (response.string("status")) {
        "need_google_check" -> return HeiboxQrState.NeedsVerification
        "expired" -> return HeiboxQrState.Expired
        "canceled", "cancelled" -> return HeiboxQrState.Canceled
        "ok" -> Unit
        else -> throw HeiboxRequestFailed("小黑盒二维码状态查询失败")
    }
    val result = response.obj("result") ?: throw HeiboxRequestFailed("小黑盒二维码状态响应缺少结果")
    return when (result.string("error")) {
        "wait" -> HeiboxQrState.Waiting
        "ready" -> HeiboxQrState.Scanned
        "cancel", "canceled", "cancelled" -> HeiboxQrState.Canceled
        "ok" -> HeiboxQrState.Confirmed(result)
        else -> HeiboxQrState.Expired
    }
}
