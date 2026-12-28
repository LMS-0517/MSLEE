package com.mslee.galaxyvoice.core.agent

/** 첫 화면에 보여 주는 Claude 연결 상태. */
enum class ConnState(val title: String, val advice: String) {
    OK("정상", "마지막 명령이 Claude와 잘 연결됐습니다."),
    NO_KEY("API 키 없음", "설정에서 Claude API 키를 입력해 주세요. 그 전에도 AI 없이 되는 명령은 됩니다."),
    BAD_KEY("API 키 오류", "키가 틀렸거나 지워졌습니다. 설정에서 키를 다시 입력해 주세요."),
    NO_CREDIT("크레딧 부족", "Claude Console의 결제 화면에서 크레딧을 충전해 주세요."),
    OFFLINE("인터넷 끊김", "와이파이나 모바일 데이터를 확인해 주세요. AI 없이 되는 명령은 됩니다."),
    BUSY("서버 붐빔", "Claude 서버가 바쁘거나 요청이 많습니다. 잠시 뒤 다시 해 보세요."),
    TIMEOUT("응답 지연", "Claude의 응답이 너무 늦었습니다. 인터넷 상태를 확인하고 다시 해 보세요."),
    OTHER("오류", "명령 기록에서 자세한 내용을 확인해 주세요."),
    UNKNOWN("확인 전", "아직 Claude를 써 본 기록이 없습니다. ‘키 확인’을 누르면 요금 없이 키를 확인합니다."),
}

/** 상태를 정하는 데 쓰는 사실들(모두 폰 안에 있는 값. 키 값 자체는 없다). */
data class ConnFacts(
    val hasKey: Boolean,
    /** 키를 마지막으로 저장한 때(0이면 모름). 이보다 이전의 결과는 지금 키의 결과가 아니다. */
    val keySavedAt: Long = 0,
    val lastOkAt: Long = 0,
    val lastFailAt: Long = 0,
    val lastFailKind: LlmException.Kind? = null,
    /** 요금 없는 키 확인이 마지막으로 성공한 때(크레딧은 모른다). */
    val keyCheckedAt: Long = 0,
    /** 지금 인터넷에 연결되어 있는지(모르면 null). */
    val online: Boolean? = null,
)

object Connection {
    /**
     * 지금 상태. 확인하지 않은 것을 "정상"으로 보이지 않는다:
     * 지금 키로 실제 명령이 성공했고 그 뒤에 실패가 없을 때만 정상이다.
     */
    fun derive(f: ConnFacts): ConnState {
        if (!f.hasKey) return ConnState.NO_KEY
        if (f.online == false) return ConnState.OFFLINE
        val okAt = f.lastOkAt.takeIf { it >= f.keySavedAt } ?: 0
        val failAt = f.lastFailAt.takeIf { it >= f.keySavedAt } ?: 0
        if (failAt > okAt && f.lastFailKind != null) {
            // 실패 뒤에 요금 없는 키 확인이 됐으면 키·인터넷 문제는 풀린 것이다(크레딧 부족은 키 확인으로 알 수 없다).
            val checkedAfter = f.keyCheckedAt > failAt
            if (checkedAfter && f.lastFailKind in CLEARED_BY_KEY_CHECK) return if (okAt > 0 && okAt > f.keySavedAt) ConnState.OK else ConnState.UNKNOWN
            return when (f.lastFailKind) {
                LlmException.Kind.AUTH -> ConnState.BAD_KEY
                LlmException.Kind.NO_CREDIT -> ConnState.NO_CREDIT
                LlmException.Kind.RATE_LIMIT, LlmException.Kind.OVERLOADED -> ConnState.BUSY
                // 실패 뒤 인터넷이 돌아왔으면 다시 확인 전으로 본다.
                LlmException.Kind.NETWORK -> if (f.online == true) ConnState.UNKNOWN else ConnState.OFFLINE
                LlmException.Kind.TIMEOUT -> ConnState.TIMEOUT
                LlmException.Kind.BAD_REQUEST, LlmException.Kind.OTHER -> ConnState.OTHER
            }
        }
        return if (okAt > 0) ConnState.OK else ConnState.UNKNOWN
    }

    private val CLEARED_BY_KEY_CHECK = setOf(
        LlmException.Kind.AUTH, LlmException.Kind.NETWORK, LlmException.Kind.TIMEOUT,
        LlmException.Kind.RATE_LIMIT, LlmException.Kind.OVERLOADED,
    )

    /** 마지막 실패 이유(첫 화면용 짧은 말). */
    fun failLabel(kind: LlmException.Kind): String = when (kind) {
        LlmException.Kind.AUTH -> "API 키 오류"
        LlmException.Kind.NO_CREDIT -> "크레딧 부족"
        LlmException.Kind.RATE_LIMIT -> "요청이 너무 많음"
        LlmException.Kind.OVERLOADED -> "서버 붐빔"
        LlmException.Kind.NETWORK -> "인터넷 연결 안 됨"
        LlmException.Kind.TIMEOUT -> "응답 시간 초과"
        LlmException.Kind.BAD_REQUEST -> "요청 형식 오류"
        LlmException.Kind.OTHER -> "기타 오류"
    }

    /** 키 확인(요금 없음)이 된 경우의 덧붙임 말. 크레딧은 알 수 없음을 밝힌다. */
    fun keyCheckNote(f: ConnFacts): String? =
        if (f.keyCheckedAt >= f.keySavedAt && f.keyCheckedAt > 0 && derive(f) == ConnState.UNKNOWN) {
            "키는 맞습니다. 크레딧은 다음 명령을 실행해 봐야 알 수 있습니다."
        } else {
            null
        }
}

/**
 * Claude 호출이 성공했는지 실패했는지 기록하는 껍데기. 대화 내용은 기록하지 않는다.
 * 첫 화면의 연결 상태는 이 기록으로 정한다(첫 화면을 열 때 따로 요금이 드는 요청을 보내지 않는다).
 */
class TrackedLlmClient(
    private val inner: LlmClient,
    private val onOk: () -> Unit,
    private val onFail: (LlmException) -> Unit,
) : LlmClient {
    override fun newSession(system: String, tools: List<ToolSpec>): LlmSession {
        val session = try {
            inner.newSession(system, tools)
        } catch (e: LlmException) {
            onFail(e)
            throw e
        }
        return object : LlmSession {
            override suspend fun start(userText: String) = track { session.start(userText) }
            override suspend fun submitToolResults(results: List<ToolResult>) = track { session.submitToolResults(results) }
        }
    }

    private inline fun track(block: () -> LlmTurn): LlmTurn = try {
        block().also { onOk() }
    } catch (e: LlmException) {
        onFail(e)
        throw e
    }
}
