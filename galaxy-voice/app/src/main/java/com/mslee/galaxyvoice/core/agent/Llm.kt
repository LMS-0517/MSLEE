package com.mslee.galaxyvoice.core.agent

enum class ParamType { STRING, INTEGER }

data class ParamSpec(
    val name: String,
    val type: ParamType,
    val description: String,
    val enumValues: List<String> = emptyList(),
)

/** AI에게 알려 주는 도구 하나의 정의. 모든 매개변수는 필수다(엄격 모드). */
data class ToolSpec(val name: String, val description: String, val params: List<ParamSpec>)

data class ToolCall(val id: String, val name: String, val args: Map<String, Any?>) {
    fun string(key: String): String? = (args[key] as? String)?.takeIf { it.isNotBlank() }

    fun int(key: String): Int? = when (val v = args[key]) {
        is Number -> v.toInt()
        is String -> v.trim().toIntOrNull()
        else -> null
    }
}

/** @param imageJpeg 함께 보낼 화면 사진(JPEG, base64). */
data class ToolResult(val callId: String, val content: String, val isError: Boolean = false, val imageJpeg: String? = null)

enum class StopKind { END, TOOL_USE, REFUSAL, MAX_TOKENS, OTHER }

data class Usage(
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheReadTokens: Long = 0,
    val cacheWriteTokens: Long = 0,
) {
    /** 캐시에서 읽은 것과 새로 쓴 것을 합친 전체 입력 토큰. */
    val totalInput: Long get() = inputTokens + cacheReadTokens + cacheWriteTokens

    operator fun plus(o: Usage) = Usage(
        inputTokens + o.inputTokens,
        outputTokens + o.outputTokens,
        cacheReadTokens + o.cacheReadTokens,
        cacheWriteTokens + o.cacheWriteTokens,
    )
}

/** AI의 응답 한 번. 도구 호출이 없으면 [text]가 사용자에게 들려줄 최종 답이다. */
/** 이어지는 대화에서 앞서 주고받은 한 차례(사용자가 시킨 말과 갤럭시가 답한 말). */
data class Exchange(val command: String, val reply: String)

data class LlmTurn(
    val text: String,
    val toolCalls: List<ToolCall>,
    val stop: StopKind,
    val usage: Usage = Usage(),
)

/** 음성 명령 한 건에 해당하는 대화. 기록은 덧붙이기만 한다. */
interface LlmSession {
    suspend fun start(userText: String): LlmTurn
    suspend fun submitToolResults(results: List<ToolResult>): LlmTurn
}

/** AI 호출 창구. 실제 구현은 ClaudeLlmClient 하나이고, 테스트에서는 가짜로 바꿔 끼운다. */
interface LlmClient {
    fun newSession(system: String, tools: List<ToolSpec>): LlmSession
}

class LlmException(val kind: Kind, message: String, cause: Throwable? = null) : Exception(message, cause) {
    enum class Kind { AUTH, NO_CREDIT, RATE_LIMIT, OVERLOADED, NETWORK, TIMEOUT, BAD_REQUEST, OTHER }

    /** 사용자에게 읽어 줄 안내. */
    fun spoken(): String = when (kind) {
        Kind.AUTH -> "Claude API 키가 올바르지 않습니다. 앱 설정에서 키를 다시 입력해 주세요."
        Kind.NO_CREDIT -> "Claude API 크레딧이 부족하거나 결제 설정이 필요합니다. Claude 콘솔에서 확인해 주세요."
        Kind.RATE_LIMIT -> "요청이 너무 많아 잠시 막혔습니다. 조금 뒤에 다시 말씀해 주세요."
        Kind.OVERLOADED -> "Claude 서버가 붐비고 있습니다. 잠시 뒤에 다시 말씀해 주세요."
        Kind.NETWORK -> "인터넷에 연결되지 않아 Claude를 쓸 수 없습니다. 인터넷 연결을 확인해 주세요."
        Kind.TIMEOUT -> "Claude의 응답이 너무 늦어 멈췄습니다. 인터넷 상태를 확인하고 다시 말씀해 주세요."
        Kind.BAD_REQUEST -> "요청 형식에 문제가 있어 처리하지 못했습니다. 기록을 공유해 주시면 고치겠습니다."
        Kind.OTHER -> "Claude와 통신하는 중에 문제가 생겼습니다."
    }
}
