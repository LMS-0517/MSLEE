package com.mslee.galaxyvoice.agent

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.BadRequestException
import com.anthropic.errors.InternalServerException
import com.anthropic.errors.OverloadedException
import com.anthropic.errors.PaymentRequiredException
import com.anthropic.errors.PermissionDeniedException
import com.anthropic.errors.RateLimitException
import com.anthropic.errors.ServiceUnavailableException
import com.anthropic.errors.UnauthorizedException
import com.anthropic.models.beta.AnthropicBeta
import com.anthropic.models.beta.messages.BetaBase64ImageSource
import com.anthropic.models.beta.messages.BetaCacheControlEphemeral
import com.anthropic.models.beta.messages.BetaContentBlockParam
import com.anthropic.models.beta.messages.BetaMessage
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaStopReason
import com.anthropic.models.beta.messages.BetaTool
import com.anthropic.models.beta.messages.BetaToolChoiceAuto
import com.anthropic.models.beta.messages.BetaToolResultBlockParam
import com.anthropic.models.beta.messages.MessageCreateParams
import com.mslee.galaxyvoice.core.agent.LlmClient
import com.mslee.galaxyvoice.core.agent.LlmException
import com.mslee.galaxyvoice.core.agent.LlmException.Kind
import com.mslee.galaxyvoice.core.agent.LlmSession
import com.mslee.galaxyvoice.core.agent.LlmTurn
import com.mslee.galaxyvoice.core.agent.ParamType
import com.mslee.galaxyvoice.core.agent.StopKind
import com.mslee.galaxyvoice.core.agent.ToolCall
import com.mslee.galaxyvoice.core.agent.ToolDefs
import com.mslee.galaxyvoice.core.agent.ToolResult
import com.mslee.galaxyvoice.core.agent.ToolSpec
import com.mslee.galaxyvoice.core.agent.Usage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import java.time.Duration

/**
 * Claude Messages API를 폰에서 직접 부르는 구현(공식 Java SDK 사용).
 *
 * 요청 설정
 * - 도구는 모두 strict, 한 번에 하나만 호출(disable_parallel_tool_use)
 * - output_config.effort = low: 단계마다 빠르게 답하도록. thinking은 보내지 않는다(모델 기본값인 적응형).
 * - 최상위 cache_control: 고정된 지시문·도구 정의와 지난 단계들을 캐시에서 읽어 요금과 지연을 줄인다.
 * - Opus·Sonnet 5.5는 거절 시 서버가 다른 모델로 다시 시도하도록 fallbacks = "default"(Haiku 5.5는 지원하지 않음).
 *
 * 대화 기록은 덧붙이기만 한다. 응답(생각 블록 포함)을 그대로 다시 보내야 하기 때문이다.
 *
 * @param baseUrl 테스트에서 가짜 서버를 가리킬 때만 쓴다.
 */
class ClaudeLlmClient(
    apiKey: String,
    private val model: String,
    baseUrl: String? = null,
    timeout: Duration = Duration.ofSeconds(90),
    maxRetries: Int = 2,
) : LlmClient {

    /** 처음 쓸 때 만든다. SDK를 불러오다 생기는 문제도 [guard] 안에서 잡히게 하려는 것이다. */
    private val clientLazy = lazy {
        AnthropicOkHttpClient.builder()
            .apiKey(apiKey)
            .timeout(timeout)
            .maxRetries(maxRetries)
            .apply { if (baseUrl != null) baseUrl(baseUrl) }
            .build()
    }

    private val client: AnthropicClient by clientLazy

    /** 다 쓴 클라이언트의 연결을 닫는다(한 번 쓰고 버리는 키 확인·연결 시험용). */
    fun close() {
        if (clientLazy.isInitialized()) runCatching { client.close() }
    }

    override fun newSession(system: String, tools: List<ToolSpec>): LlmSession = guard { Session(system, tools) }

    /**
     * 연결 시험: 실제 명령과 같은 도구 목록·설정으로 짧은 요청을 보낸다.
     * 키와 모델뿐 아니라 요청 형식(도구 정의 포함)이 서버에서 받아들여지는지까지 확인하려는 것이다.
     * 답한 글을 돌려준다.
     */
    suspend fun ping(): String {
        val turn = newSession("연결 시험입니다. 도구를 쓰지 말고 한 단어로만 답합니다.", ToolDefs.ALL)
            .start("연결 시험입니다. '정상'이라고만 답하세요.")
        return when {
            turn.text.isNotBlank() -> turn.text.trim()
            turn.stop == StopKind.REFUSAL -> "(요청이 거절됨)"
            turn.toolCalls.isNotEmpty() -> "(도구 호출: ${turn.toolCalls.first().name})"
            else -> "(빈 응답)"
        }
    }

    /**
     * 요금 없는 키 확인: 모델 목록을 한 개만 받아 본다(메시지를 보내지 않으므로 토큰이 들지 않는다).
     * 키가 맞는지, 인터넷과 서버에 닿는지만 알 수 있고 크레딧은 알 수 없다.
     */
    suspend fun checkKey() {
        try {
            runInterruptible(Dispatchers.IO) {
                client.models().list(com.anthropic.models.models.ModelListParams.builder().limit(1L).build())
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            throw toLlmException(e)
        } catch (e: LinkageError) {
            throw LlmException(LlmException.Kind.OTHER, "Claude SDK를 이 기기에서 불러오지 못했습니다: $e", e)
        }
    }

    private inner class Session(system: String, tools: List<ToolSpec>) : LlmSession {
        private val params: MessageCreateParams.Builder = MessageCreateParams.builder()
            .model(model)
            .maxTokens(MAX_TOKENS)
            .system(system)
            .cacheControl(BetaCacheControlEphemeral.builder().build())
            .outputConfig(BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.LOW).build())
            .apply {
                if (tools.isNotEmpty()) {
                    tools.forEach { addTool(it.toBetaTool()) }
                    toolChoice(BetaToolChoiceAuto.builder().disableParallelToolUse(true).build())
                }
                if (supportsServerFallback(model)) {
                    fallbacksDefault()
                    addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01)
                }
            }

        override suspend fun start(userText: String): LlmTurn = send { params.addUserMessage(userText) }

        override suspend fun submitToolResults(results: List<ToolResult>): LlmTurn = send {
            params.addUserMessageOfContentBlockParams(
                results.map {
                    BetaContentBlockParam.ofToolResult(
                        BetaToolResultBlockParam.builder()
                            .toolUseId(it.callId)
                            .apply {
                                val image = it.imageJpeg
                                if (image == null) {
                                    content(it.content)
                                } else {
                                    // 화면 사진은 글과 함께 도구 결과 안에 넣는다.
                                    contentOfBlocks(
                                        listOf(
                                            BetaToolResultBlockParam.Content.Block.ofText(it.content),
                                            BetaToolResultBlockParam.Content.Block.ofImage(
                                                BetaBase64ImageSource.builder()
                                                    .data(image)
                                                    .mediaType(BetaBase64ImageSource.MediaType.IMAGE_JPEG)
                                                    .build(),
                                            ),
                                        ),
                                    )
                                }
                            }
                            .isError(it.isError)
                            .build(),
                    )
                },
            )
        }

        private suspend fun send(append: () -> Unit): LlmTurn {
            append()
            val message: BetaMessage = try {
                runInterruptible(Dispatchers.IO) { client.beta().messages().create(params.build()) }
            } catch (e: Exception) {
                // 사용자가 정지를 눌러 끊긴 경우는 오류가 아니라 취소다.
                currentCoroutineContext().ensureActive()
                throw toLlmException(e)
            } catch (e: LinkageError) {
                throw sdkBroken(e)
            }
            val turn = guard { message.toTurn() }
            // 거절된 응답은 내용이 비어 있어 기록에 넣지 않는다(대화는 여기서 끝난다).
            if (turn.stop != StopKind.REFUSAL) params.addMessage(message)
            return turn
        }
    }

    companion object {
        const val MODEL_OPUS = "claude-opus-5-5"
        const val MODEL_SONNET = "claude-sonnet-5-5"
        const val MODEL_HAIKU = "claude-haiku-5-5"
        val MODELS = listOf(MODEL_HAIKU, MODEL_SONNET, MODEL_OPUS)

        /** 기본 모델: 단계마다 가장 빨리 답하고 명령 1건에 몇 원 수준인 Haiku. 어려운 일은 설정에서 Sonnet·Opus로. */
        const val MODEL_DEFAULT = MODEL_HAIKU

        private const val MAX_TOKENS = 16_000L

        fun supportsServerFallback(model: String): Boolean = model == MODEL_OPUS || model == MODEL_SONNET

        private fun ToolSpec.toBetaTool(): BetaTool {
            val properties = BetaTool.InputSchema.Properties.builder()
            for (p in params) {
                val schema = LinkedHashMap<String, Any>()
                schema["type"] = when (p.type) {
                    ParamType.STRING -> "string"
                    ParamType.INTEGER -> "integer"
                }
                schema["description"] = p.description
                if (p.enumValues.isNotEmpty()) schema["enum"] = p.enumValues
                properties.putAdditionalProperty(p.name, JsonValue.from(schema))
            }
            return BetaTool.builder()
                .name(name)
                .description(description)
                .strict(true)
                .inputSchema(
                    BetaTool.InputSchema.builder()
                        .properties(properties.build())
                        .required(params.map { it.name })
                        .putAdditionalProperty("additionalProperties", JsonValue.from(false))
                        .build(),
                )
                .build()
        }

        private fun BetaMessage.toTurn(): LlmTurn {
            val stop = when (stopReason().orElse(null)) {
                BetaStopReason.END_TURN, BetaStopReason.STOP_SEQUENCE -> StopKind.END
                BetaStopReason.TOOL_USE -> StopKind.TOOL_USE
                BetaStopReason.REFUSAL -> StopKind.REFUSAL
                BetaStopReason.MAX_TOKENS -> StopKind.MAX_TOKENS
                else -> StopKind.OTHER
            }
            val u = usage()
            val usage = Usage(
                inputTokens = u.inputTokens(),
                outputTokens = u.outputTokens(),
                cacheReadTokens = u.cacheReadInputTokens().orElse(0L),
                cacheWriteTokens = u.cacheCreationInputTokens().orElse(0L),
            )
            if (stop == StopKind.REFUSAL) return LlmTurn("", emptyList(), stop, usage)

            val text = StringBuilder()
            val calls = ArrayList<ToolCall>()
            for (block in content()) {
                if (block.isText()) {
                    if (text.isNotEmpty()) text.append('\n')
                    text.append(block.asText().text())
                } else if (block.isToolUse()) {
                    val use = block.asToolUse()
                    val input = use._input().convert(Map::class.java).orEmpty()
                    calls += ToolCall(use.id(), use.name(), input.entries.associate { it.key.toString() to it.value })
                }
            }
            return LlmTurn(text.toString(), calls, stop, usage)
        }

        /**
         * SDK의 클래스를 이 기기에서 불러오지 못하는 경우(폰의 실행 환경이 SDK와 맞지 않을 때)를
         * 앱이 죽는 대신 읽을 수 있는 오류로 바꾼다. 기록에 원인이 남아 고칠 수 있다.
         */
        private inline fun <T> guard(block: () -> T): T = try {
            block()
        } catch (e: LinkageError) {
            throw sdkBroken(e)
        }

        private fun sdkBroken(e: LinkageError) = LlmException(
            LlmException.Kind.OTHER,
            "Claude SDK를 이 기기에서 불러오지 못했습니다: $e" + (e.cause?.let { " / 원인: $it" } ?: ""),
            e,
        )

        fun toLlmException(e: Exception): LlmException {
            if (e is LlmException) return e
            val detail = e.message ?: e.javaClass.simpleName
            val kind = when (e) {
                is UnauthorizedException, is PermissionDeniedException -> Kind.AUTH
                is PaymentRequiredException -> Kind.NO_CREDIT
                is RateLimitException -> Kind.RATE_LIMIT
                is OverloadedException, is InternalServerException, is ServiceUnavailableException -> Kind.OVERLOADED
                is BadRequestException ->
                    if (detail.contains("credit balance", ignoreCase = true)) Kind.NO_CREDIT else Kind.BAD_REQUEST
                is AnthropicServiceException -> if (e.statusCode() >= 500) Kind.OVERLOADED else Kind.BAD_REQUEST
                is AnthropicIoException, is java.io.IOException -> if (timedOut(e)) Kind.TIMEOUT else Kind.NETWORK
                else -> Kind.OTHER
            }
            return LlmException(kind, "${e.javaClass.simpleName}: $detail", e)
        }

        /** 원인을 따라가며 시간 초과였는지 본다(연결은 됐는데 답이 오지 않은 경우). */
        private fun timedOut(e: Throwable): Boolean {
            var t: Throwable? = e
            var depth = 0
            while (t != null && depth++ < 8) {
                if (t is java.net.SocketTimeoutException || t is java.io.InterruptedIOException && t.message?.contains("timeout", true) == true) return true
                if (t.message?.contains("timed out", ignoreCase = true) == true || t.message?.contains("timeout", ignoreCase = true) == true) return true
                t = t.cause
            }
            return false
        }
    }
}
