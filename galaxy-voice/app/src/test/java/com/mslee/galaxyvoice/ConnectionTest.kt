package com.mslee.galaxyvoice

import com.mslee.galaxyvoice.agent.ClaudeLlmClient
import com.mslee.galaxyvoice.core.agent.ConnFacts
import com.mslee.galaxyvoice.core.agent.ConnState
import com.mslee.galaxyvoice.core.agent.Connection
import com.mslee.galaxyvoice.core.agent.LlmException
import com.mslee.galaxyvoice.core.agent.ToolDefs
import com.mslee.galaxyvoice.core.agent.TrackedLlmClient
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Duration

/** 첫 화면의 연결 상태: 가짜 서버 응답 → 기록 → 상태. */
class ConnectionTest {
    private val server = MockWebServer()

    @Before fun start() = server.start()
    @After fun stop() = runCatching { server.shutdown() }.let { }

    private fun client(timeout: Duration = Duration.ofSeconds(10)) =
        ClaudeLlmClient("sk-ant-test-key", ClaudeLlmClient.MODEL_OPUS, server.url("/").toString(), timeout, maxRetries = 0)

    private fun error(type: String, message: String) = """{"type":"error","error":{"type":"$type","message":"$message"}}"""
    private val okMessage =
        """{"id":"msg_1","type":"message","role":"assistant","model":"claude-opus-5-5","content":[{"type":"text","text":"정상"}],"stop_reason":"end_turn","stop_sequence":null,"usage":{"input_tokens":10,"output_tokens":2}}"""

    private fun enqueue(code: Int, body: String) {
        server.enqueue(MockResponse().setResponseCode(code).setHeader("content-type", "application/json").setBody(body))
    }

    /** 한 번 부르고, 기록기가 받은 결과로 상태를 정한다. */
    private fun stateAfterCall(c: ClaudeLlmClient = client(), online: Boolean? = true): ConnState = runBlocking {
        var okAt = 0L
        var failAt = 0L
        var kind: LlmException.Kind? = null
        val tracked = TrackedLlmClient(c, { okAt = 10 }, { e -> failAt = 10; kind = e.kind })
        try {
            tracked.newSession("지시문", ToolDefs.ALL).start("명령")
        } catch (_: LlmException) {
        }
        Connection.derive(ConnFacts(hasKey = true, keySavedAt = 1, lastOkAt = okAt, lastFailAt = failAt, lastFailKind = kind, online = online))
    }

    @Test
    fun `가짜 응답마다 상태를 구분한다`() {
        enqueue(200, okMessage)
        assertEquals(ConnState.OK, stateAfterCall())
        enqueue(401, error("authentication_error", "invalid x-api-key"))
        assertEquals(ConnState.BAD_KEY, stateAfterCall())
        enqueue(400, error("invalid_request_error", "Your credit balance is too low to access the Anthropic API."))
        assertEquals(ConnState.NO_CREDIT, stateAfterCall())
        enqueue(429, error("rate_limit_error", "slow down"))
        assertEquals(ConnState.BUSY, stateAfterCall())
        enqueue(529, error("overloaded_error", "Overloaded"))
        assertEquals(ConnState.BUSY, stateAfterCall())
    }

    @Test
    fun `응답이 오지 않으면 시간 초과로 구분한다`() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        assertEquals(ConnState.TIMEOUT, stateAfterCall(client(Duration.ofMillis(800))))
    }

    @Test
    fun `서버에 닿지 않으면 인터넷 끊김으로 본다`() {
        server.shutdown()
        assertEquals(ConnState.OFFLINE, stateAfterCall(online = null))
        // 폰이 인터넷에 연결되어 있지 않다고 알려 주면 바로 인터넷 끊김.
        assertEquals(ConnState.OFFLINE, Connection.derive(ConnFacts(hasKey = true, lastOkAt = 5, online = false)))
    }

    @Test
    fun `키가 없거나 확인하지 않은 것은 정상으로 보이지 않는다`() {
        assertEquals(ConnState.NO_KEY, Connection.derive(ConnFacts(hasKey = false, lastOkAt = 5)))
        assertEquals(ConnState.UNKNOWN, Connection.derive(ConnFacts(hasKey = true)))
        // 키를 바꾸기 전의 성공은 지금 키의 성공이 아니다.
        assertEquals(ConnState.UNKNOWN, Connection.derive(ConnFacts(hasKey = true, keySavedAt = 100, lastOkAt = 50)))
        // 실패 뒤에 성공하면 정상, 성공 뒤에 실패하면 실패.
        assertEquals(ConnState.OK, Connection.derive(ConnFacts(hasKey = true, lastFailAt = 10, lastFailKind = LlmException.Kind.AUTH, lastOkAt = 20)))
        assertEquals(ConnState.BAD_KEY, Connection.derive(ConnFacts(hasKey = true, lastOkAt = 10, lastFailAt = 20, lastFailKind = LlmException.Kind.AUTH)))
    }

    @Test
    fun `요금 없는 키 확인은 키 오류를 풀지만 크레딧은 정상이라고 하지 않는다`() {
        val badKey = ConnFacts(hasKey = true, keySavedAt = 5, lastFailAt = 10, lastFailKind = LlmException.Kind.AUTH, keyCheckedAt = 20)
        assertEquals(ConnState.UNKNOWN, Connection.derive(badKey))
        assertTrue(Connection.keyCheckNote(badKey)!!.contains("크레딧"))
        val noCredit = badKey.copy(lastFailKind = LlmException.Kind.NO_CREDIT)
        assertEquals(ConnState.NO_CREDIT, Connection.derive(noCredit))
        assertNull(Connection.keyCheckNote(noCredit))
    }

    @Test
    fun `키 확인은 메시지를 보내지 않고 모델 목록만 받아 본다`() = runBlocking {
        enqueue(200, """{"data":[{"id":"claude-opus-5-5","type":"model","display_name":"Claude Opus 5.5","created_at":"2026-01-01T00:00:00Z"}],"has_more":false,"first_id":"claude-opus-5-5","last_id":"claude-opus-5-5"}""")
        client().checkKey()
        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertTrue(req.path!!, req.path!!.startsWith("/v1/models"))
        enqueue(401, error("authentication_error", "invalid x-api-key"))
        try {
            client().checkKey()
            assertTrue("예외가 나야 한다", false)
        } catch (e: LlmException) {
            assertEquals(LlmException.Kind.AUTH, e.kind)
            assertFalse(e.message!!.contains("sk-ant-test-key"))
        }
    }

    @Test
    fun `실패 이유를 짧게 알린다`() {
        for (k in LlmException.Kind.entries) assertTrue(Connection.failLabel(k).isNotBlank())
        assertTrue(LlmException(LlmException.Kind.TIMEOUT, "x").spoken().contains("늦"))
    }
}
