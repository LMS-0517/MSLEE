package com.mslee.galaxyvoice.core.voice

import com.mslee.galaxyvoice.core.safety.YesNo

/**
 * 앱이 소리 내어 읽는 동안에도 마이크를 열어 두면(말 끊고 대답하기), 스피커 소리가 마이크로 다시 들어올 수 있다.
 * 들은 말에서 그 메아리를 걸러 낸다.
 *
 * 원칙: 잘못 거르면 "승인으로 잘못 치는" 쪽이 아니라 "한 번 더 묻는" 쪽으로 틀리게 한다.
 * - 들은 말 전체가 읽고 있는 문장 안에 그대로 들어 있으면 메아리로 보고 버린다(빈 문자열).
 * - 앞부분이 메아리이고 뒤에 사용자의 말이 붙어 있으면, 앞의 메아리 낱말만 떼어 낸다.
 *   단, 거절·망설임의 말("안", "아니", "취소"…)과 한 글자 낱말은 절대 떼지 않는다.
 */
object Echo {
    private val SKIP = Regex("[\\s\\p{Punct}·…‘’“”'\"]+")
    private val WORDS = Regex("\\s+")

    fun normalize(text: String): String = text.lowercase().replace(SKIP, "")

    /**
     * @param heard 마이크로 들은 말
     * @param spoken 그동안 앱이 읽은(읽고 있던) 문장
     * @param minStripWords 앞에서 이만큼 이상의 낱말이 메아리일 때만 떼어 낸다. 확인 답은 1, 명령은 2
     *   (명령은 "카카오톡 다시 열어"처럼 앞 낱말이 우연히 안내 문장에 들어 있을 수 있어서).
     * @return 사용자가 한 말로 보이는 부분. 메아리뿐이면 빈 문자열.
     */
    fun residue(heard: String, spoken: String, minStripWords: Int = 1): String {
        val said = heard.trim()
        if (said.isEmpty()) return ""
        val echo = normalize(spoken)
        if (echo.isEmpty()) return said
        val whole = normalize(said)
        if (whole.isEmpty() || echo.contains(whole)) return ""

        val words = said.split(WORDS).filter { it.isNotBlank() }
        var strip = 0
        while (strip < words.size) {
            val w = normalize(words[strip])
            if (w.length < 2 || YesNo.hasRefusal(words[strip]) || !echo.contains(w)) break
            strip++
        }
        if (strip < minStripWords || strip == 0) return said
        return words.drop(strip).joinToString(" ")
    }
}
