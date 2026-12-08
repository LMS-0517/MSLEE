package com.mslee.galaxyvoice.core.voice

/**
 * 음성 인식기가 말이 끝났다고 판단한 문장이 정말 끝난 것인지 짐작한다.
 * 인식기는 잠깐 숨 고르는 사이에도 말을 끊어 버리므로, 문장이 "~한테", "~에서", "~하고"처럼
 * 이어질 말로 끝났으면 조금 더 들어 뒷말을 붙인다.
 */
object Utterance {
    enum class Ending {
        /** 명령으로 끝맺었다(보내줘, 열어, 해요 …). 더 기다리지 않는다. */
        FINISHED,
        /** 조사·연결어로 끝났다. 뒷말이 올 가능성이 크다. */
        UNFINISHED,
        /** 어느 쪽인지 모른다(이름만 말했을 때 등). 잠깐만 더 들어 본다. */
        UNSURE,
    }

    /** 뒤에 말이 이어지는 끝말. 긴 것부터 비교한다. */
    private val CONTINUING = listOf(
        "그러니까", "해가지고", "가지고", "이라고", "그리고", "그래서", "그런데", "그러면", "으니까",
        "에게", "한테", "께서", "에서", "으로", "라고", "다고", "냐고", "자고", "하고", "해서", "는데", "은데", "인데",
        "니까", "면서", "으면", "려고", "지만", "거나", "든지", "부터", "까지", "보다", "처럼", "이랑", "근데", "그럼", "혹시",
        "에", "로", "을", "를", "은", "는", "의", "도", "만", "과", "고", "서", "면", "며", "랑", "및", "또", "좀", "께",
    ).sortedByDescending { it.length }

    /** 명령·대답을 끝맺는 끝말. */
    private val CLOSING = Regex(
        "(요|다|까|죠|지|자|라|줘|춰|둬|해|돼|어|아|여|워|려|뤄|겨|혀|내|와|봐|놔|켜|꺼|써|쳐|가|니|냐|네|게|래|세|셔|오|마|야|임|함|음|끝)$",
    )
    private val STOP_WORDS = setOf("그만", "됐어", "끝", "취소")
    private val TRAILING = Regex("[\\s.!?~…,]+$")
    private val WORDS = Regex("\\s+")

    fun ending(text: String): Ending {
        val trimmed = text.replace(TRAILING, "")
        if (trimmed.isBlank()) return Ending.FINISHED
        // 쉼표나 말줄임표로 끝났으면 말하다 멈춘 것이다.
        if (text.trimEnd().let { it.endsWith(",") || it.endsWith("…") || it.endsWith("...") }) return Ending.UNFINISHED
        val last = trimmed.split(WORDS).last()
        if (last.last() !in '가'..'힣') return Ending.UNSURE
        if (last in STOP_WORDS) return Ending.FINISHED // "그만"은 "~만"으로 끝나지만 끝맺는 말이다
        if (CONTINUING.any { last.endsWith(it) }) return Ending.UNFINISHED
        if (CLOSING.containsMatchIn(last)) return Ending.FINISHED
        return Ending.UNSURE
    }
}
