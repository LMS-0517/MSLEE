package com.mslee.galaxyvoice.core.agent

import com.mslee.galaxyvoice.core.action.AppIndex
import com.mslee.galaxyvoice.core.action.Contact
import java.net.URLEncoder

/** 열 주소와 그 주소를 열 앱. [packageName]이 null이면 폰의 기본 앱(브라우저 등)이 연다. */
data class Link(val uri: String, val packageName: String?, val appLabel: String, val routeOpened: Boolean = false)

/**
 * 지도·검색 앱 주소. 주소 형식은 각 회사의 공식 안내를 따른다.
 * - 네이버 지도: nmap://search?query=…&appname=앱 ID (NAVER Cloud "지도 앱 연동 URL Scheme")
 * - 카카오맵: kakaomap://search?q=… (카카오맵 URL Scheme)
 * - 구글 지도: https://www.google.com/maps/dir/?api=1&destination=… (Google Maps URLs)
 * 네이버·카카오의 길찾기 주소는 좌표가 있어야 해서, 목적지를 검색한 화면까지 열고 길찾기는 사용자가 누른다.
 * 구글 지도는 이름만으로 길찾기 화면을 연다.
 */
object MapLinks {
    const val APP_ID = "com.mslee.galaxyvoice"
    const val NAVER_MAP = "com.nhn.android.nmap"
    const val KAKAO_MAP = "net.daum.android.map"
    const val GOOGLE_MAPS = "com.google.android.apps.maps"
    const val NAVER = "com.nhn.android.search"
    const val YOUTUBE = "com.google.android.youtube"

    fun navigate(place: String, apps: AppIndex): Link {
        val q = enc(place)
        return when {
            apps.has(NAVER_MAP) -> Link("nmap://search?query=$q&appname=$APP_ID", NAVER_MAP, "네이버 지도")
            apps.has(KAKAO_MAP) -> Link("kakaomap://search?q=$q", KAKAO_MAP, "카카오맵")
            apps.has(GOOGLE_MAPS) -> Link(googleRoute(q), GOOGLE_MAPS, "구글 지도", routeOpened = true)
            // 지도 앱이 없으면 브라우저로 구글 지도 길찾기를 연다.
            else -> Link(googleRoute(q), null, "구글 지도(웹)", routeOpened = true)
        }
    }

    fun search(where: SearchTarget, query: String, apps: AppIndex): Link {
        val q = enc(query)
        return when (where) {
            SearchTarget.MAP -> when {
                apps.has(NAVER_MAP) -> Link("nmap://search?query=$q&appname=$APP_ID", NAVER_MAP, "네이버 지도")
                apps.has(KAKAO_MAP) -> Link("kakaomap://search?q=$q", KAKAO_MAP, "카카오맵")
                apps.has(GOOGLE_MAPS) -> Link("https://www.google.com/maps/search/?api=1&query=$q", GOOGLE_MAPS, "구글 지도")
                else -> Link("https://www.google.com/maps/search/?api=1&query=$q", null, "구글 지도(웹)")
            }
            SearchTarget.YOUTUBE -> Link(
                "https://www.youtube.com/results?search_query=$q",
                YOUTUBE.takeIf { apps.has(it) },
                "유튜브",
            )
            SearchTarget.WEB -> if (apps.has(NAVER)) {
                Link("https://m.search.naver.com/search.naver?query=$q", NAVER, "네이버")
            } else {
                Link("https://www.google.com/search?q=$q", null, "인터넷")
            }
        }
    }

    private fun googleRoute(q: String) = "https://www.google.com/maps/dir/?api=1&destination=$q"

    /** 주소에 넣을 수 있게 바꾼다. 빈칸은 %20(일부 앱은 +를 빈칸으로 읽지 않는다). */
    fun enc(s: String): String = URLEncoder.encode(s.trim(), "UTF-8").replace("+", "%20")

    private fun AppIndex.has(packageName: String): Boolean = apps.any { it.packageName == packageName }
}

/** 연락처에서 찾은 사람 고르기(폰 안에서만). */
object ContactPick {
    const val MAX_CHOICES = 4

    /** 이름이 똑같은 사람이 있으면 그 사람만, 없으면 찾은 전부. 같은 번호는 하나로, 휴대전화를 앞에. */
    fun narrow(name: String, found: List<Contact>): List<Contact> {
        val key = norm(name)
        val exact = found.filter { norm(it.name) == key }
        val pool = (exact.ifEmpty { found }).distinctBy { it.name to it.number.filter(Char::isDigit) }
        // 한 사람에게 번호가 여럿이면 휴대전화 번호만 남긴다(휴대전화가 하나도 없으면 모두).
        return pool.groupBy { it.name }.flatMap { (_, numbers) ->
            val mobile = numbers.filter { isMobile(it) }
            if (mobile.isNotEmpty()) mobile else numbers
        }
    }

    /** "1번", "첫 번째", "김과장" 같은 답에서 고른 번호(0부터). 모르면 null. */
    fun choose(answer: String, options: List<Contact>): Int? {
        val a = norm(answer)
        if (REFUSE.containsMatchIn(a)) return null
        val core = ANSWER_TAIL.replace(a, "")
        ORDINALS.forEachIndexed { i, words -> if (i < options.size && (core in words || a in words)) return i }
        val byName = options.indices.filter { i -> norm(options[i].name).let { it.isNotEmpty() && (a.contains(it) || it.contains(a) && a.length >= 2) } }
        return byName.singleOrNull()
    }

    private val REFUSE = Regex("아니|말고|몰라|없어|없다|취소|그만|둘다|다아니")
    private val ANSWER_TAIL = Regex("(?:이요|요|으로해줘|로해줘|으로해|로해|으로|로|거요|거|걸로|이에요|예요|입니다|이야|야)$")

    private fun isMobile(c: Contact): Boolean =
        c.type.contains("휴대") || c.type.contains("mobile", ignoreCase = true) || c.number.filter(Char::isDigit).startsWith("01")

    private fun norm(s: String) = s.replace(Regex("[\\s.,!?~]"), "").lowercase()

    private val ORDINALS = listOf(
        listOf("1번", "일번", "첫번째", "첫째", "첫번", "하나", "1"),
        listOf("2번", "이번", "두번째", "둘째", "두번", "둘", "2"),
        listOf("3번", "삼번", "세번째", "셋째", "세번", "셋", "3"),
        listOf("4번", "사번", "네번째", "넷째", "네번", "넷", "4"),
    )
}

/** Claude를 쓸 수 없을 때 AI 없이 되는 비슷한 명령을 알려 준다. */
object Suggest {
    fun forCommand(command: String): String {
        val c = command.replace(" ", "")
        val example = when {
            c.contains("전화") || c.contains("통화") -> "‘엄마한테 전화해’"
            c.contains("문자") || c.contains("메시지") -> "‘엄마한테 늦는다고 문자 보내’"
            c.contains("길") || c.contains("가는") || c.contains("내비") || c.contains("네비") || c.contains("지도") -> "‘강남역 길찾기’"
            c.contains("날씨") -> "‘오늘 날씨 어때’"
            c.contains("검색") || c.contains("찾아") -> "‘고양이 검색해’"
            c.contains("노래") || c.contains("음악") || c.contains("곡") -> "‘다음 곡’"
            c.contains("알람") || c.contains("깨워") || c.contains("타이머") -> "‘7시에 깨워 줘’"
            c.contains("열어") || c.contains("실행") || c.contains("켜") -> "‘카톡 열어’"
            else -> null
        }
        return if (example != null) {
            "AI 없이 되는 명령은 지금도 됩니다. 예를 들어 ${example}처럼 말해 보세요."
        } else {
            "AI 없이 되는 명령은 지금도 됩니다. ‘뭐 할 수 있어’라고 물어보세요."
        }
    }
}

/** 기록·화면·공유 내용에 API 키가 섞이지 않게 가린다. */
object Redact {
    private val KEY = Regex("sk-ant-[A-Za-z0-9_\\-]{4,}")
    private val BEARER = Regex("(?i)(x-api-key|authorization)\\s*[:=]\\s*\\S+")

    fun secrets(text: String): String = text.replace(KEY, "sk-ant-****").replace(BEARER) { "${it.groupValues[1]}: ****" }
}
