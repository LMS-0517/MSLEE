package com.mslee.galaxyvoice.core.voice

/**
 * 사용자가 설정에 적어 둔 "내 단어장". 자주 잘못 들리는 말을 바른 말로 바꾼다.
 * 한 줄에 하나, `잘못 들린 말 = 바른 말` (또는 `=>`, `->`, `→`). 띄어쓰기는 달라도 같은 말로 본다.
 * 바른 말만 적은 줄은 바꾸지 않고, 인식기에 "이런 말이 나올 수 있다"는 힌트로만 쓴다.
 */
class Corrections(lines: List<String>) {
    private class Rule(val pattern: Regex, val replacement: String, val wrongLength: Int)

    private val rules: List<Rule>

    /** 인식기에 미리 알려 줄 말(바른 말들). */
    val words: List<String>

    init {
        val parsed = ArrayList<Rule>()
        val known = LinkedHashSet<String>()
        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val parts = line.split(ARROW, limit = 2).map { it.trim() }
            if (parts.size == 2 && parts[0].isNotEmpty() && parts[1].isNotEmpty()) {
                // 바른 말이 이미 적혀 있는 곳은 그대로 둔다("민승 = 이민승"이 "이민승"을 "이이민승"으로 만들지 않게).
                val pattern = Regex("(?:${loose(parts[1])})|(?:${loose(parts[0])})", RegexOption.IGNORE_CASE)
                parsed += Rule(pattern, parts[1], parts[0].length)
                known += parts[1]
            } else if (parts.size == 1) {
                known += parts[0]
            }
        }
        // 긴 말부터 바꿔서 짧은 규칙이 긴 규칙의 일부를 먼저 바꾸지 않게 한다.
        rules = parsed.sortedByDescending { it.wrongLength }
        words = known.toList()
    }

    fun apply(text: String): String =
        rules.fold(text) { acc, rule -> rule.pattern.replace(acc, Regex.escapeReplacement(rule.replacement)) }

    val isEmpty: Boolean get() = rules.isEmpty()

    private companion object {
        val ARROW = Regex("\\s*(?:=>|->|→|=)\\s*")

        /** 글자 사이에 띄어쓰기가 있든 없든 맞게 한다("부산 권역" = "부산권역"). */
        fun loose(word: String): String =
            word.filterNot { it.isWhitespace() }.map { Regex.escape(it.toString()) }.joinToString("\\s*")
    }
}
