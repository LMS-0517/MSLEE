package com.mslee.galaxyvoice.core.voice

/**
 * 잘못 들린 이름을 가깝게 맞추기 위한 한글 비교.
 * 글자를 자모로 풀어 비교하므로 "가톡"과 "카톡", "이민성"과 "이민승"처럼 소리가 비슷한 말이 가깝게 나온다.
 */
object Hangul {
    private const val BASE = 0xAC00
    private const val LAST = 0xD7A3
    private val CHO = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"
    private val JUNG = "ㅏㅐㅑㅒㅓㅔㅕㅖㅗㅘㅙㅚㅛㅜㅝㅞㅟㅠㅡㅢㅣ"
    private val JONG = listOf(
        "", "ㄱ", "ㄲ", "ㄳ", "ㄴ", "ㄵ", "ㄶ", "ㄷ", "ㄹ", "ㄺ", "ㄻ", "ㄼ", "ㄽ", "ㄾ", "ㄿ", "ㅀ",
        "ㅁ", "ㅂ", "ㅄ", "ㅅ", "ㅆ", "ㅇ", "ㅈ", "ㅊ", "ㅋ", "ㅌ", "ㅍ", "ㅎ",
    )
    private val SKIP = Regex("[\\s\\p{Punct}·…‘’“”]+")

    /** 띄어쓰기·문장부호를 빼고 소문자로 만든 뒤 한글은 자모로 푼다. */
    fun jamo(text: String): String = buildString {
        for (c in text.lowercase().replace(SKIP, "")) {
            val code = c.code
            if (code in BASE..LAST) {
                val i = code - BASE
                append(CHO[i / 588]).append(JUNG[i % 588 / 28]).append(JONG[i % 28])
            } else {
                append(c)
            }
        }
    }

    /** 두 문자열의 편집 거리. */
    fun distance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            }
            val t = prev
            prev = cur
            cur = t
        }
        return prev[b.length]
    }

    /** [query]가 [text]의 어느 부분과 가장 가까운지의 거리(부분 일치용). */
    fun substringDistance(query: String, text: String): Int {
        if (query.isEmpty()) return 0
        if (text.isEmpty()) return query.length
        // 첫 줄을 0으로 두어 text 어디서든 시작할 수 있게 한다.
        var prev = IntArray(text.length + 1)
        var cur = IntArray(text.length + 1)
        for (i in 1..query.length) {
            cur[0] = i
            for (j in 1..text.length) {
                val cost = if (query[i - 1] == text[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            }
            val t = prev
            prev = cur
            cur = t
        }
        return prev.min()
    }

    /**
     * 이만큼까지는 잘못 들린 것으로 보고 같은 말로 친다(자모 수 기준).
     * 짧은 말은 조금만 달라도 다른 말이 되므로 엄격하게, 너무 짧으면(한 글자) 아예 맞추지 않는다.
     */
    fun tolerance(jamoLength: Int): Int = when {
        jamoLength < 4 -> 0
        jamoLength <= 9 -> 1
        jamoLength <= 15 -> 2
        else -> 3
    }

    /**
     * 후보 가운데 [query]와 가장 가까운 것 하나. 허용 거리 안이고, 다음으로 가까운 것보다 분명히 가까울 때만 돌려준다.
     * @param key 후보를 비교할 글자들(앱 이름과 별칭처럼 여러 개일 수 있다)
     * @param partial 켜면 후보 글자의 일부와도 비교한다(대화방 이름처럼 긴 글자 속의 이름)
     */
    fun <T> closest(query: String, items: List<T>, partial: Boolean = false, key: (T) -> List<String>): T? {
        val q = jamo(query)
        val limit = tolerance(q.length)
        if (limit == 0) return null
        var best: T? = null
        var bestD = Int.MAX_VALUE
        var secondD = Int.MAX_VALUE
        for (item in items) {
            val d = key(item).minOfOrNull { k ->
                val kj = jamo(k)
                if (partial && kj.length > q.length) substringDistance(q, kj) else distance(q, kj)
            } ?: continue
            when {
                d < bestD -> {
                    secondD = bestD
                    bestD = d
                    best = item
                }
                d < secondD -> secondD = d
            }
        }
        return if (best != null && bestD <= limit && bestD < secondD) best else null
    }
}
