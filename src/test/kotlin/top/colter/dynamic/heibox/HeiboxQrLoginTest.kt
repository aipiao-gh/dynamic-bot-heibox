package top.colter.dynamic.heibox

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import top.colter.dynamic.core.plugin.PublisherLoginResult
import top.colter.dynamic.core.plugin.PublisherLoginStatus
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class HeiboxQrLoginTest {
    @Test
    fun `official challenge uses a relative expiry and one decoded token`() {
        val result = json("""{"qr_url":"https://api.xiaoheihe.cn/account/qr_login/?qr=a%2Bb","expire":120}""")
        val qr = parseQrChallenge(result, 100)
        assertEquals("a+b", qr.token)
        assertEquals(220L, qr.expiresAt)
        assertFailsWith<HeiboxRequestFailed> {
            parseQrChallenge(json("""{"qr_url":"https://example.com/account/qr_login/?qr=test"}"""), 100)
        }
    }

    @Test
    fun `maps waiting verification and terminal states`() {
        assertEquals(HeiboxQrState.Waiting, parseQrState(json("""{"status":"ok","result":{"error":"wait"}}""")))
        assertEquals(HeiboxQrState.Scanned, parseQrState(json("""{"status":"ok","result":{"error":"ready"}}""")))
        assertEquals(HeiboxQrState.Canceled, parseQrState(json("""{"status":"ok","result":{"error":"cancel"}}""")))
        assertEquals(HeiboxQrState.Expired, parseQrState(json("""{"status":"ok","result":{"error":"expired"}}""")))
        assertEquals(HeiboxQrState.NeedsVerification, parseQrState(json("""{"status":"need_google_check"}""")))
        assertIs<HeiboxQrState.Confirmed>(parseQrState(json("""{"status":"ok","result":{"error":"ok"}}""")))
    }

    @Test
    fun `reports scan before storing the confirmed session`() = runBlocking {
        val events = mutableListOf<String>()
        val responses = listOf(HeiboxQrState.Scanned, HeiboxQrState.Confirmed(json("{}"))).iterator()
        val client = object : HeiboxQrClient {
            override suspend fun create() = challenge()
            override suspend fun poll(challenge: HeiboxQrChallenge) = responses.next()
            override suspend fun complete(result: JsonObject): HeiboxSession {
                events.add("confirmed")
                return HeiboxSession(userId = "43")
            }
        }
        val result = HeiboxQrLogin(client).run(
            onQrCode = { events.add("qr") },
            onStatusChanged = { events.add(it.status.name) },
            onConnected = {
                events.add("saved:${it.userId}")
                PublisherLoginResult(PublisherLoginStatus.SUCCESS, "已连接")
            },
        )
        assertEquals(PublisherLoginStatus.SUCCESS, result.status)
        assertEquals(listOf("qr", "PENDING", "confirmed", "saved:43"), events)
    }

    @Test
    fun `canceling a pending request never saves a session`() = runBlocking {
        val polling = CompletableDeferred<Unit>()
        val client = object : HeiboxQrClient {
            override suspend fun create() = challenge()
            override suspend fun poll(challenge: HeiboxQrChallenge): HeiboxQrState {
                polling.complete(Unit)
                awaitCancellation()
            }
            override suspend fun complete(result: JsonObject): HeiboxSession = error("unexpected completion")
        }
        val job = launch { HeiboxQrLogin(client).run({}, {}, { error("unexpected session write") }) }
        polling.await()
        job.cancelAndJoin()
    }

    @Test
    fun `local expiry stops an unanswered request`() = runBlocking {
        val client = object : HeiboxQrClient {
            override suspend fun create() = HeiboxQrChallenge(challenge().url, "test", Instant.now().epochSecond + 1)
            override suspend fun poll(challenge: HeiboxQrChallenge): HeiboxQrState = awaitCancellation()
            override suspend fun complete(result: JsonObject): HeiboxSession = error("unexpected completion")
        }
        val result = HeiboxQrLogin(client).run({}, {}, { error("unexpected session write") })
        assertEquals(PublisherLoginStatus.EXPIRED, result.status)
    }

    private fun challenge() = HeiboxQrChallenge("https://api.xiaoheihe.cn/account/qr_login/?qr=test", "test", Instant.now().epochSecond + 60)

    private fun json(input: String) = Json.parseToJsonElement(input).jsonObject
}
