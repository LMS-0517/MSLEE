package com.mslee.galaxyvoice.core.voice

/** 호출어를 얼마나 너그럽게 알아들을지. 한도가 클수록 잘 깨어나지만 엉뚱한 말에도 깨어나기 쉽다. */
enum class WakeSensitivity(val label: String, val limit: Int) {
    STRICT("엄격하게", 1),
    NORMAL("보통", 3),
    LOOSE("느슨하게", 4),
}

/**
 * 폰 안의 작은 인식기가 받아 적은 글이 "갤럭시"로 시작하는지 본다.
 * 작은 인식기는 "켈럭시", "갤록시"처럼 비슷한 소리로 적기도 해서, 글자가 아니라 소리(자모)의 차이로 판단한다.
 * 비슷한 소리끼리 바뀐 것(ㄱ↔ㅋ, ㅐ↔ㅔ)은 절반만 센다.
 *
 * @param extraNames 사용자가 호출어 시험에서 "이렇게 들려도 호출어"라고 더한 말. 거의 똑같이 들렸을 때만 인정한다.
 */
class WakeMatcher(
    private val sensitivity: WakeSensitivity = WakeSensitivity.NORMAL,
    extraNames: List<String> = emptyList(),
) {
    /** @property name 호출어로 본 앞부분(들린 그대로) @property rest 그 뒤에 이어진 말 @property cost 소리 차이(0이면 똑같음) */
    data class Hit(val name: String, val rest: String, val cost: Int)

    private val extras = extraNames.map(::clean).filter { it.length in MIN_EXTRA..MAX_EXTRA }.distinct().map(Hangul::jamo)

    fun match(text: String): Hit? {
        val words = text.trim().split(SPACE).map(::clean).filter { it.isNotEmpty() }
        if (words.isEmpty()) return null
        var best: Hit? = null
        fun consider(head: String, rest: List<String>) {
            val cost = cost(head) ?: return
            if (best == null || cost < best!!.cost) best = Hit(head, rest.joinToString(" "), cost)
        }
        consider(words[0], words.drop(1))
        // "갤럭 시"처럼 한 낱말이 둘로 적힌 경우
        if (words.size > 1) consider(words[0] + words[1], words.drop(2))
        // "갤럭시카톡 열어줘"처럼 뒷말이 붙어 적힌 경우
        if (words[0].length > GLUED_FROM) consider(words[0].take(NAME.length), listOf(words[0].drop(NAME.length)) + words.drop(1))
        return best
    }

    /** [head]가 호출어로 들릴 만하면 소리 차이를, 아니면 null을 돌려준다. */
    private fun cost(head: String): Int? {
        // "갤럭시야", "갤럭시아"처럼 부르는 말이 붙은 것은 떼고 본다.
        val bare = if (head.length > 2 && head.last() in CALLING) head.dropLast(1) else head
        val sound = Hangul.jamo(bare)
        var best: Int? = null
        if (bare !in NOT_NAME) {
            val d = distance(sound, NAME_SOUND)
            if (d <= sensitivity.limit) best = d
        }
        for (extra in extras) {
            val d = distance(sound, extra)
            if (d <= EXTRA_LIMIT && (best == null || d < best)) best = d
        }
        return best
    }

    companion object {
        const val NAME = "갤럭시"
        private val NAME_SOUND = Hangul.jamo(NAME)
        private val SPACE = Regex("\\s+")
        private val JUNK = Regex("[^\\p{L}\\p{N}]+")
        private const val CALLING = "야아"

        /** 소리는 가깝지만 다른 낱말. 호출어로 보지 않는다. */
        private val NOT_NAME = setOf("갤러리", "갤러리아")
        private const val GLUED_FROM = 4
        private const val MIN_EXTRA = 2
        private const val MAX_EXTRA = 6
        private const val EXTRA_LIMIT = 1

        /** 서로 헷갈려 적히기 쉬운 소리 묶음. 같은 묶음 안에서 바뀐 것은 절반(1)만 센다. */
        private val NEAR = listOf("ㄱㅋㄲ", "ㄷㅌㄸ", "ㅂㅍㅃ", "ㅅㅆ", "ㅈㅊㅉ", "ㅐㅔㅒㅖ", "ㅓㅗ", "ㅣㅟㅢ", "ㅡㅜ")

        fun clean(word: String): String = word.replace(JUNK, "")

        private fun swap(a: Char, b: Char): Int = when {
            a == b -> 0
            NEAR.any { a in it && b in it } -> 1
            else -> 2
        }

        /** 자모 단위 편집 거리. 빠지거나 더해진 소리는 2, 바뀐 소리는 2(비슷한 소리면 1). */
        fun distance(a: String, b: String): Int {
            var prev = IntArray(b.length + 1) { it * 2 }
            var cur = IntArray(b.length + 1)
            for (i in 1..a.length) {
                cur[0] = i * 2
                for (j in 1..b.length) {
                    cur[j] = minOf(prev[j] + 2, cur[j - 1] + 2, prev[j - 1] + swap(a[i - 1], b[j - 1]))
                }
                val t = prev
                prev = cur
                cur = t
            }
            return prev[b.length]
        }
    }
}
