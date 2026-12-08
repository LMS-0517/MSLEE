package com.mslee.galaxyvoice

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.mslee.galaxyvoice.agent.ClaudeLlmClient
import com.mslee.galaxyvoice.core.agent.LlmException
import com.mslee.galaxyvoice.core.agent.StopKind
import com.mslee.galaxyvoice.core.agent.SystemPrompt
import com.mslee.galaxyvoice.core.agent.ToolDefs
import com.mslee.galaxyvoice.core.agent.ToolResult
import com.mslee.galaxyvoice.core.agent.Usage
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.time.Duration

/** 공식 SDK가 실제로 내보내는 요청을 가짜 서버로 받아 형식을 확인한다. */
class ClaudeLlmClientTest {
    private val server = MockWebServer()
    private val json = ObjectMapper()

    @Before fun start() = server.start()
    @After fun stop() = server.shutdown()

    private fun client(model: String = ClaudeLlmClient.MODEL_OPUS) =
        ClaudeLlmClient("sk-ant-test-key", model, server.url("/").toString(), Duration.ofSeconds(10), maxRetries = 0)

    private fun enqueue(body: String, code: Int = 200) {
        server.enqueue(MockResponse().setResponseCode(code).setHeader("content-type", "application/json").setBody(body))
    }

    private fun message(content: String, stop: String, usage: String = """{"input_tokens":1200,"output_tokens":40,"cache_read_input_tokens":900,"cache_creation_input_tokens":100}""") =
        """{"id":"msg_1","type":"message","role":"assistant","model":"claude-opus-5-5","content":[$content],"stop_reason":"$stop","stop_sequence":null,"usage":$usage}"""

    private fun body(): JsonNode = json.readTree(server.takeRequest().body.readUtf8())

    @Test
    fun `첫 요청의 형식`() = runBlocking {
        enqueue(message("""{"type":"text","text":"열겠습니다."},{"type":"tool_use","id":"toolu_1","name":"open_app","input":{"app_name":"카카오톡"}}""", "tool_use"))
        val turn = client().newSession(SystemPrompt.TEXT, ToolDefs.ALL).start("[명령]\n카톡 열어서 확인해줘")

        assertEquals(StopKind.TOOL_USE, turn.stop)
        assertEquals("열겠습니다.", turn.text)
        val call = turn.toolCalls.single()
        assertEquals("toolu_1", call.id)
        assertEquals("open_app", call.name)
        assertEquals("카카오톡", call.string("app_name"))
        assertEquals(Usage(1200, 40, 900, 100), turn.usage)
        assertEquals(2200, turn.usage.totalInput)

        val request = server.takeRequest()
        assertTrue(request.path!!.startsWith("/v1/messages"))
        // 키는 인증 헤더로만 나간다(SDK 버전에 따라 x-api-key 또는 Authorization).
        val sentKey = request.getHeader("x-api-key") ?: request.getHeader("Authorization")?.removePrefix("Bearer ")
        assertEquals("sk-ant-test-key", sentKey)
        assertFalse(request.path!!.contains("sk-ant-test-key"))
        assertTrue(request.getHeader("anthropic-beta")!!.contains("server-side-fallback-2026-07-01"))
        val b = json.readTree(request.body.readUtf8())
        assertEquals("claude-opus-5-5", b["model"].asText())
        assertEquals(16000, b["max_tokens"].asInt())
        assertEquals(SystemPrompt.TEXT, b["system"].asText())
        assertEquals("low", b["output_config"]["effort"].asText())
        assertEquals("ephemeral", b["cache_control"]["type"].asText())
        assertEquals("default", b["fallbacks"].asText())
        assertEquals("auto", b["tool_choice"]["type"].asText())
        assertTrue(b["tool_choice"]["disable_parallel_tool_use"].asBoolean())
        // Opus 5.5는 생각이 항상 켜져 있어 thinking을 보내지 않는다. 샘플링 값도 보내지 않는다.
        assertNull(b["thinking"])
        assertNull(b["temperature"])
        assertFalse(b.has("stream") && b["stream"].asBoolean())

        val tools = b["tools"]
        assertEquals(ToolDefs.ALL.map { it.name }, tools.map { it["name"].asText() })
        for (tool in tools) {
            assertTrue(tool["name"].asText(), tool["strict"].asBoolean())
            val schema = tool["input_schema"]
            assertEquals("object", schema["type"].asText())
            assertFalse(schema["additionalProperties"].asBoolean(true))
            // strict 모드: 모든 속성이 required에 있어야 한다.
            assertEquals(schema["properties"].fieldNames().asSequence().toSet(), schema["required"].map { it.asText() }.toSet())
        }
        val scroll = tools.first { it["name"].asText() == "scroll" }["input_schema"]["properties"]
        assertEquals(listOf("up", "down", "left", "right"), scroll["direction"]["enum"].map { it.asText() })
        assertEquals("integer", scroll["element_id"]["type"].asText())

        val messages = b["messages"]
        assertEquals(1, messages.size())
        assertEquals("user", messages[0]["role"].asText())
    }

    @Test
    fun `도구 결과를 보낼 때 앞선 응답을 그대로 덧붙인다`() = runBlocking {
        val thinking = """{"type":"thinking","thinking":"","signature":"sig-abc123"}"""
        enqueue(message("""$thinking,{"type":"tool_use","id":"toolu_1","name":"tap","input":{"element_id":3,"purpose":"대화방 열기"}}""", "tool_use"))
        enqueue(message("""{"type":"text","text":"완료했습니다."}""", "end_turn"))
        val session = client().newSession("지시문", ToolDefs.ALL)

        val first = session.start("명령")
        assertEquals(3, first.toolCalls.single().int("element_id"))
        val second = session.submitToolResults(listOf(ToolResult("toolu_1", "눌렀습니다.\n\n[현재 화면]\n앱: 카카오톡", isError = false)))
        assertEquals(StopKind.END, second.stop)
        assertEquals("완료했습니다.", second.text)
        assertTrue(second.toolCalls.isEmpty())

        body()
        val messages = body()["messages"]
        assertEquals(listOf("user", "assistant", "user"), messages.map { it["role"].asText() })
        val assistant = messages[1]["content"]
        assertEquals("thinking", assistant[0]["type"].asText())
        assertEquals("sig-abc123", assistant[0]["signature"].asText())
        assertEquals("tool_use", assistant[1]["type"].asText())
        assertEquals(3, assistant[1]["input"]["element_id"].asInt())
        val result = messages[2]["content"][0]
        assertEquals("tool_result", result["type"].asText())
        assertEquals("toolu_1", result["tool_use_id"].asText())
        assertTrue(result["content"].asText().contains("[현재 화면]"))
        assertFalse(result["is_error"].asBoolean())
    }

    @Test
    fun `오류 결과에는 is_error를 붙인다`() = runBlocking {
        enqueue(message("""{"type":"tool_use","id":"toolu_9","name":"tap","input":{"element_id":99,"purpose":"x"}}""", "tool_use"))
        enqueue(message("""{"type":"text","text":"네"}""", "end_turn"))
        val session = client().newSession("지시문", ToolDefs.ALL)
        session.start("명령")
        session.submitToolResults(listOf(ToolResult("toolu_9", "없는 번호입니다.", isError = true)))
        body()
        assertTrue(body()["messages"][2]["content"][0]["is_error"].asBoolean())
    }

    @Test
    fun `화면 사진은 도구 결과 안에 글과 함께 넣는다`() = runBlocking {
        enqueue(message("""{"type":"tool_use","id":"toolu_5","name":"look","input":{"reason":"버튼 확인"}}""", "tool_use"))
        enqueue(message("""{"type":"text","text":"네"}""", "end_turn"))
        val session = client().newSession("지시문", ToolDefs.ALL)
        session.start("명령")
        session.submitToolResults(listOf(ToolResult("toolu_5", "화면 사진입니다.", isError = false, imageJpeg = "QUJD")))
        body()
        val result = body()["messages"][2]["content"][0]
        assertEquals("tool_result", result["type"].asText())
        assertEquals("toolu_5", result["tool_use_id"].asText())
        val blocks = result["content"]
        assertEquals(listOf("text", "image"), blocks.map { it["type"].asText() })
        assertEquals("화면 사진입니다.", blocks[0]["text"].asText())
        assertEquals("base64", blocks[1]["source"]["type"].asText())
        assertEquals("image/jpeg", blocks[1]["source"]["media_type"].asText())
        assertEquals("QUJD", blocks[1]["source"]["data"].asText())
    }

    @Test
    fun `Haiku에는 fallbacks를 보내지 않는다`() = runBlocking {
        enqueue(message("""{"type":"text","text":"네"}""", "end_turn"))
        client(ClaudeLlmClient.MODEL_HAIKU).newSession("지시문", ToolDefs.ALL).start("명령")
        val request = server.takeRequest()
        val b = json.readTree(request.body.readUtf8())
        assertEquals("claude-haiku-5-5", b["model"].asText())
        assertNull(b["fallbacks"])
        assertFalse(request.getHeader("anthropic-beta").orEmpty().contains("fallback"))
        assertEquals("low", b["output_config"]["effort"].asText())
    }

    @Test
    fun `거절 응답은 내용을 읽지 않고 거절로 알린다`() = runBlocking {
        enqueue("""{"id":"msg_r","type":"message","role":"assistant","model":"claude-opus-5-5","content":[],"stop_reason":"refusal","stop_sequence":null,"stop_details":{"type":"refusal","category":"cyber","explanation":"x"},"usage":{"input_tokens":10,"output_tokens":0}}""")
        val turn = client().newSession("지시문", ToolDefs.ALL).start("명령")
        assertEquals(StopKind.REFUSAL, turn.stop)
        assertTrue(turn.toolCalls.isEmpty())
        assertEquals(Usage(10, 0, 0, 0), turn.usage)
    }

    @Test
    fun `연결 시험은 실제 명령과 같은 도구 목록으로 보낸다`() = runBlocking {
        enqueue(message("""{"type":"text","text":"정상"}""", "end_turn"))
        assertEquals("정상", client().ping())
        val b = body()
        assertEquals(ToolDefs.ALL.map { it.name }, b["tools"].map { it["name"].asText() })
        assertEquals("auto", b["tool_choice"]["type"].asText())
    }

    @Test
    fun `서버 오류를 종류별로 나눈다`() = runBlocking {
        fun error(type: String, message: String) = """{"type":"error","error":{"type":"$type","message":"$message"}}"""
        val cases = listOf(
            Triple(401, error("authentication_error", "invalid x-api-key"), LlmException.Kind.AUTH),
            Triple(403, error("permission_error", "not allowed"), LlmException.Kind.AUTH),
            Triple(429, error("rate_limit_error", "slow down"), LlmException.Kind.RATE_LIMIT),
            Triple(529, error("overloaded_error", "Overloaded"), LlmException.Kind.OVERLOADED),
            Triple(500, error("api_error", "boom"), LlmException.Kind.OVERLOADED),
            Triple(400, error("invalid_request_error", "Your credit balance is too low to access the Anthropic API."), LlmException.Kind.NO_CREDIT),
            Triple(400, error("invalid_request_error", "tools.0.input_schema: bad"), LlmException.Kind.BAD_REQUEST),
            Triple(404, error("not_found_error", "model: claude-x"), LlmException.Kind.BAD_REQUEST),
        )
        for ((code, payload, kind) in cases) {
            enqueue(payload, code)
            try {
                client().newSession("지시문", ToolDefs.ALL).start("명령")
                fail("$code 응답인데 예외가 나지 않았다")
            } catch (e: LlmException) {
                assertEquals("$code", kind, e.kind)
                assertFalse(e.message!!.contains("sk-ant-test-key"))
                assertTrue(e.spoken().isNotBlank())
            }
        }
    }

    @Test
    fun `연결이 안 되면 네트워크 오류로 알린다`() = runBlocking {
        server.shutdown()
        try {
            client().newSession("지시문", ToolDefs.ALL).start("명령")
            fail("예외가 나지 않았다")
        } catch (e: LlmException) {
            assertEquals(LlmException.Kind.NETWORK, e.kind)
        }
    }
}
