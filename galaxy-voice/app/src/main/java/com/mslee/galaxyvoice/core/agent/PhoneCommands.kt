package com.mslee.galaxyvoice.core.agent

import com.mslee.galaxyvoice.core.action.Direction
import com.mslee.galaxyvoice.core.action.GlobalAction
import com.mslee.galaxyvoice.core.action.SettingsPage

/**
 * v0.2.0에서 늘린, AI 없이 폰 안에서 처리하는 명령(전화·문자·길찾기·검색·설정 화면·캡처·넘기기·시간·도움말).
 * [FastCommands]와 같은 원칙이다: 확실할 때만 잡고, 애매하면 null을 돌려준다.
 */
internal object PhoneCommands {

    fun parse(text: String, tight: String): FastCommand? {
        if (HELP.matches(tight)) return FastCommand.Help
        parseInfo(tight)?.let { return it }
        parseGlobal(tight)?.let { return it }
        parseSettings(text, tight)?.let { return it }
        parseScroll(tight)?.let { return it }
        parseSms(text)?.let { return it }
        parseCall(text)?.let { return it }
        parseNavigate(text)?.let { return it }
        parseSearch(text, tight)?.let { return it }
        return null
    }

    /** 하지 말라는 말("전화 걸지 마", "보내지 말고", "안 해도 돼"). 이런 말로는 아무것도 실행하지 않는다. */
    fun isNegative(text: String): Boolean = NEGATIVE.containsMatchIn(text)

    // ---------- 도움말·정보 ----------

    private fun parseInfo(tight: String): FastCommand? = when {
        TIME.matches(tight) -> FastCommand.Info(InfoKind.TIME)
        DATE.matches(tight) -> FastCommand.Info(InfoKind.DATE)
        BATTERY.matches(tight) -> FastCommand.Info(InfoKind.BATTERY)
        else -> null
    }

    // ---------- 시스템 동작·설정 화면 ----------

    private fun parseGlobal(tight: String): FastCommand? = when {
        QUICK_SETTINGS.matches(tight) -> FastCommand.Global(GlobalAction.QUICK_SETTINGS)
        SCREENSHOT.matches(tight) -> FastCommand.Global(GlobalAction.SCREENSHOT)
        LOCK.matches(tight) -> FastCommand.Global(GlobalAction.LOCK_SCREEN)
        else -> null
    }

    private fun parseSettings(text: String, tight: String): FastCommand? {
        SETTINGS_PAGE.matchEntire(tight)?.let { m ->
            val page = pageOf(m.groupValues[1]) ?: return null
            return FastCommand.OpenSettings(page)
        }
        TOGGLE.matchEntire(tight)?.let { m ->
            val page = pageOf(m.groupValues[1]) ?: return null
            return FastCommand.OpenSettings(page, toggle = if (m.groupValues[2] == "켜") "켜" else "꺼")
        }
        return null
    }

    private fun pageOf(word: String): SettingsPage? = when (word.lowercase()) {
        "와이파이", "와이파이", "wifi", "와파", "무선랜" -> SettingsPage.WIFI
        "블루투스", "bluetooth" -> SettingsPage.BLUETOOTH
        "디스플레이", "화면", "밝기" -> SettingsPage.DISPLAY
        "소리", "사운드", "진동", "벨소리" -> SettingsPage.SOUND
        "배터리" -> SettingsPage.BATTERY
        "위치", "gps" -> SettingsPage.LOCATION
        "앱", "어플", "애플리케이션", "어플리케이션" -> SettingsPage.APPS
        "알림" -> SettingsPage.NOTIFICATIONS
        "접근성" -> SettingsPage.ACCESSIBILITY
        "데이터", "모바일데이터" -> SettingsPage.DATA
        "비행기모드", "비행모드" -> SettingsPage.AIRPLANE
        "nfc" -> SettingsPage.NFC
        "날짜", "시간", "날짜와시간", "날짜시간" -> SettingsPage.DATE
        else -> null
    }

    private fun parseScroll(tight: String): FastCommand? {
        val m = SCROLL.matchEntire(tight) ?: return null
        val subject = m.groupValues[1]
        val where = m.groupValues[2]
        val verb = m.groupValues[3]
        // "내려줘"만으로는 무엇을 내리라는지 모른다. "화면"이나 "아래로/위로"가 있어야 한다.
        if (subject.isEmpty() && where.isEmpty()) return null
        val dir = when {
            where.contains("위") -> Direction.UP
            where.isNotEmpty() -> Direction.DOWN
            verb == "올려" -> Direction.UP
            else -> Direction.DOWN
        }
        return FastCommand.ScrollScreen(dir)
    }

    // ---------- 전화·문자 ----------

    private fun parseCall(text: String): FastCommand? {
        CALL_VERB.matchEntire(text)?.let { m -> return party(m.groupValues[1] + m.groupValues[2], numberParticleOk = true)?.let { FastCommand.Call(it) } }
        CALL_TO.matchEntire(text)?.let { m -> return party(m.groupValues[1], numberParticleOk = false)?.let { FastCommand.Call(it) } }
        return null
    }

    private fun parseSms(text: String): FastCommand? {
        if (OTHER_MESSENGER.containsMatchIn(text)) return null
        SMS_QUOTE.matchEntire(text)?.let { m ->
            val to = party(m.groupValues[1], numberParticleOk = true) ?: return null
            if (MEDIA.containsMatchIn(m.groupValues[2])) return null
            return FastCommand.Sms(to, body(m.groupValues[2]))
        }
        SMS_PLAIN.matchEntire(text)?.let { m ->
            val to = party(m.groupValues[1], numberParticleOk = true) ?: return null
            val rest = m.groupValues[2]
            if (MEDIA.containsMatchIn(rest)) return null
            return FastCommand.Sms(to, body(rest))
        }
        return null
    }

    /**
     * 받는 사람. 숫자가 대부분이면 번호, 아니면 연락처 이름으로 본다.
     * "다시", "아무한테"처럼 사람을 가리키지 않는 말이면 null.
     */
    private fun party(raw: String, numberParticleOk: Boolean): Party? {
        var t = raw.trim()
        var particle = ""
        for (p in PARTICLES) {
            if (t.endsWith(p) && t.length > p.length) {
                t = t.removeSuffix(p).trim()
                particle = p
                break
            }
        }
        if (t.isEmpty()) return null
        val digits = t.filter { it.isDigit() || it == '+' }
        if (PHONE.matches(t) && digits.count { it.isDigit() } >= 3) return Party.Number(digits)
        if (t.any { it.isDigit() } && !numberParticleOk) return null
        // "학교로 간다고"의 "로"처럼, 사람 이름 뒤에는 "한테/에게/께"만 온다.
        if (particle in PLACE_PARTICLES) return null
        val words = t.split(Regex("\\s+"))
        if (words.size > 2 || words.any { w -> NOT_NAME_ENDINGS.any { w.endsWith(it) } }) return null
        if (t.length > MAX_NAME || t.any { it.isDigit() } || t in NOT_A_PERSON || NOT_A_PERSON_PART.containsMatchIn(t)) return null
        // "내일 엄마한테", "이따 전화해"처럼 때를 말하면 지금 할 일이 아니다(Claude가 판단한다).
        if (words.any { it in NOT_A_PERSON || it in TIME_WORDS }) return null
        return Party.Name(t)
    }

    /** 문자 내용 다듬기: 따옴표 안의 말, "늦는다고" → "늦는다". 그 밖에는 들은 그대로(보내기 전에 고칠 수 있다). */
    private fun body(raw: String): String {
        var b = raw.trim().trim(',', ':', ' ')
        QUOTED.find(b)?.let { return it.groupValues[1].trim() }
        b = when {
            b.endsWith("다고") -> b.dropLast(1)
            b.endsWith("자고") || b.endsWith("냐고") -> b.dropLast(1)
            b.endsWith("이라고") -> b.dropLast(3)
            else -> b
        }
        return b.trim()
    }

    // ---------- 길찾기·검색 ----------

    private fun parseNavigate(text: String): FastCommand? {
        val m = NAV_WAY.matchEntire(text) ?: NAV_ROAD.matchEntire(text) ?: NAV_WORD.matchEntire(text) ?: NAV_GUIDE.matchEntire(text) ?: return null
        val place = place(m.groupValues[1]) ?: return null
        return FastCommand.Navigate(place)
    }

    private fun parseSearch(text: String, tight: String): FastCommand? {
        if (WEATHER.matches(tight)) {
            val day = if (tight.startsWith("내일")) "내일 " else "오늘 "
            return FastCommand.Search(SearchTarget.WEB, "${day}날씨")
        }
        val m = SEARCH.matchEntire(text) ?: return null
        val where = m.groupValues[1]
        val query = m.groupValues[2].trim().removeSuffix("을").removeSuffix("를").trim()
        val verb = m.groupValues[3]
        if (query.isEmpty() || query.length > MAX_QUERY) return null
        val target = when (where) {
            "유튜브" -> SearchTarget.YOUTUBE
            "지도", "네이버지도", "네이버 지도", "카카오맵", "구글지도", "구글 지도" -> SearchTarget.MAP
            "" -> SearchTarget.WEB
            else -> SearchTarget.WEB
        }
        // "찾아"는 어디서 찾을지 말했을 때만 잡는다("카톡에서 엄마 찾아줘"는 화면을 봐야 한다).
        if (verb.startsWith("찾") && where.isEmpty()) return null
        // 다른 앱 안에서 찾으라는 말은 화면을 봐야 한다.
        if (query.contains("에서")) return null
        return FastCommand.Search(target, query)
    }

    private fun place(raw: String): String? {
        var t = raw.trim()
        for (p in listOf("까지", "으로", "로", "에")) {
            if (t.endsWith(p) && t.length > p.length + 1) {
                t = t.removeSuffix(p).trim()
                break
            }
        }
        if (t.isEmpty() || t.length > MAX_PLACE || t in VAGUE_PLACE) return null
        // "다른 길", "빠른 길", "음성으로 안내"처럼 길이나 안내 방식을 꾸미는 말은 목적지가 아니다.
        val words = t.split(Regex("\\s+"))
        if (words.any { it in NOT_PLACE } || NOT_PLACE_PART.containsMatchIn(t)) return null
        if (words.size == 1 && t.length >= 2 && t.last() in "는른운던ㄴ" ) return null
        return t
    }

    // ---------- 규칙 ----------

    private const val P = "(?:줘|줘요|주세요|줄래|줄래요|주라|주십시오|봐|봐요|줘봐)?"
    private const val MAX_NAME = 20
    private const val MAX_PLACE = 30
    private const val MAX_QUERY = 40

    private val NEGATIVE = Regex(
        "(?:하|걸|보내|열|켜|끄|틀|누르|찾|맞추|올리|내리|부르|알리|가)지\\s*(?:마|말|않|맙)" +
            "|안\\s*(?:해도|걸어도|보내도|열어도|돼)|하면\\s*안|(?:^|\\s)말고(?:\\s|$)|하지\\s*말",
    )

    private val HELP = Regex(
        "^(?:(?:너|넌|갤럭시)?(?:뭐|무엇|무얼|뭘)(?:을|를)?(?:할수있어|할수있니|할수있나요|할줄알아|해줄수있어|할수있는지알려$P)|" +
            "(?:할수있는(?:거|것|일|명령|기능)(?:들)?(?:이|은|좀)?(?:뭐야|뭐있어|알려$P))|" +
            "도움말|사용법(?:알려$P)?|명령어(?:목록)?(?:알려$P|뭐있어|보여$P)?)\\??$",
    )

    private val TIME = Regex("^(?:지금)?(?:몇시|시간)(?:야|이야|예요|에요|입니까|인지|인가요|니)?(?:알려$P)?\\??$")
    private val DATE = Regex("^(?:오늘)?(?:며칠|몇일|날짜|무슨요일|몇월며칠|몇월몇일)(?:야|이야|예요|에요|이지|인지|인가요|이니)?(?:알려$P)?\\??$")
    private val BATTERY = Regex(
        "^배터리(?:가|는)?(?:얼마나|얼마|몇퍼센트|몇프로|잔량|상태)?(?:남았어|남았니|남았나요|야|이야|예요|에요|확인해$P|알려$P)?\\??$",
    )

    private val QUICK_SETTINGS = Regex("^(?:빠른설정|빠른설정창|퀵패널|퀵설정|상단바|제어판)(?:을|를|좀)?(?:열어|내려|보여|띄워)(?:해)?$P$")
    private val SCREENSHOT = Regex("^(?:화면캡처|화면캡쳐|캡처|캡쳐|스크린샷|스샷|화면찍어|화면저장)(?:좀)?(?:해|찍어|떠|저장해)?(?:해)?$P$")
    private val LOCK = Regex("^(?:화면|폰|휴대폰|핸드폰)(?:을|를|좀)?(?:잠가|잠궈|잠금|꺼|끄기)(?:해)?$P$")

    private const val PAGE_WORD =
        "(와이파이|wifi|와파|무선랜|블루투스|bluetooth|디스플레이|화면|밝기|소리|사운드|진동|벨소리|배터리|위치|gps|앱|어플|애플리케이션|어플리케이션|알림|접근성|" +
            "데이터|모바일데이터|비행기모드|비행모드|nfc|날짜와시간|날짜시간|날짜|시간)"
    private val SETTINGS_PAGE = Regex("^$PAGE_WORD(?:설정)(?:화면|창|메뉴)?(?:으로|로|을|를|좀)?(?:열어|보여|띄워|들어가|가|이동|켜)?(?:해)?$P$", RegexOption.IGNORE_CASE)
    private val TOGGLE = Regex("^(와이파이|wifi|와파|블루투스|bluetooth|위치|gps|데이터|모바일데이터|비행기모드|비행모드|nfc)(?:을|를|좀)?(켜|꺼|끄)(?:기)?$P$", RegexOption.IGNORE_CASE)

    private val SCROLL = Regex("^(화면(?:을|좀)?|스크롤(?:을|좀)?)?(아래로|밑으로|위로|맨위로|맨아래로|맨밑으로|조금아래로|조금위로)?(내려|올려|넘겨|스크롤|스크롤해)(?:해)?$P$")

    /** 이름이나 번호 뒤에 붙는 말. 긴 것부터. */
    private val PARTICLES = listOf("한테", "에게", "께", "으로", "로", "에")
    private val PLACE_PARTICLES = setOf("으로", "로", "에")
    /** 이름이 아니라 말의 일부로 끝나는 낱말("늦는다고", "가서", "오면"). */
    private val NOT_NAME_ENDINGS = listOf("고", "면", "을", "를")
    private val PHONE = Regex("^\\+?[0-9][0-9\\-\\s]{1,18}[0-9]$")
    private val NOT_A_PERSON = setOf(
        "다시", "나", "저", "내", "아무", "아무나", "누구", "누구한테", "그", "이", "그사람", "그 사람", "여기", "거기", "저기",
        "영상", "영상통화", "지금", "빨리", "좀", "한번", "한 번", "또", "방금", "아까",
    )
    private val TIME_WORDS = setOf(
        "나중", "나중에", "다음", "다음에", "이따", "이따가", "있다가", "내일", "오늘", "모레", "지금", "바로", "먼저", "꼭", "그냥", "얼른", "빨리",
        "아침", "아침에", "저녁", "저녁에", "밤", "밤에", "점심", "점심에", "주말", "주말에", "언제", "매일", "집", "회사", "학교", "사무실",
    )
    private val NOT_A_PERSON_PART = Regex("영상|화상|페이스톡|보이스톡|카톡|카카오|문자|메시지|전화|통화")

    private const val CALL_WORD = "(?:전화|통화)"
    private val CALL_VERB = Regex("^(.+?)\\s*(한테|에게|께|에|으로|로)?\\s*${CALL_WORD}\\s*(?:를|좀)?\\s*(?:좀\\s*)?(?:걸어|해|연결해|넣어|부탁해|드려|걸기)\\s*(?:줘|줘요|주세요|줄래|줄래요|주라|봐|봐요)?$")
    private val CALL_TO = Regex("^(.+?)\\s*(?:한테|에게|께)\\s*${CALL_WORD}$")

    private const val SMS_WORD = "(?:문자메시지|문자|메시지|메세지|문자 메시지)"
    private const val SMS_VERB = "(?:보내|해|남겨|써|전해|보내기)\\s*(?:줘|줘요|주세요|줄래|줄래요|주라|봐|봐요)?"
    private val SMS_QUOTE = Regex("^(.+?(?:한테|에게|께|으로|로))\\s+(.+?)\\s*(?:이라고|라고)?\\s*${SMS_WORD}\\s*(?:를|로)?\\s*(?:좀\\s*)?$SMS_VERB$")
    /** 내용은 보내라는 말 뒤에 띄어 쓰거나 쉼표를 찍고 말한 것만 받는다("보내야 돼", "보내라고 했어"는 명령이 아니다). */
    private val SMS_PLAIN = Regex("^(.+?(?:한테|에게|께|으로|로))\\s*${SMS_WORD}\\s*(?:를)?\\s*(?:좀\\s*)?$SMS_VERB(?:\\s*[,:]\\s*|\\s+|$)(.*)$")
    /** 사진·파일처럼 문자 앱에서 직접 골라야 하는 것은 화면을 봐야 한다. */
    private val MEDIA = Regex("사진|동영상|영상|파일|링크|위치|캡처|스샷|녹음")
    private val OTHER_MESSENGER = Regex("카톡|카카오톡|텔레그램|라인으로|인스타|디엠|DM|페이스북|메신저")
    private val QUOTED = Regex("^[\"'“‘「](.+?)[\"'”’」](?:이?라고)?$")

    private const val TP = "\\s*(?:줘|줘요|주세요|줄래|줄래요|주라|봐|봐요)?"
    private val NAV_WAY = Regex("^(.+?)\\s*(?:까지|으로|로|에)?\\s*(?:가는\\s*(?:길|방법|경로)|경로)\\s*(?:좀\\s*)?(?:찾아|알려|안내해|보여|검색해)?$TP$")
    private val NAV_ROAD = Regex("^(.+?)\\s*(?:까지|으로|로)?\\s*길\\s*(?:좀\\s*)?(?:찾아|알려|안내해|보여)$TP$")
    private val NAV_WORD = Regex("^(.+?)\\s*(?:까지|으로|로)?\\s*(?:길\\s*찾기|길\\s*안내|내비|네비|내비게이션|네비게이션)\\s*(?:해|켜|시작|실행|시작해)?$TP$")
    private val NAV_GUIDE = Regex("^(.+?)\\s*(?:까지|으로|로)\\s*(?:안내|길안내)\\s*(?:해|시작해)?$TP$")
    private val NOT_PLACE = setOf(
        "다른", "빠른", "느린", "가까운", "최단", "최적", "지름", "돌아", "아까", "아까그", "지금", "그", "이", "저", "새", "새로운",
        "한국어", "영어", "일본어", "중국어", "음성", "소리", "목소리", "말", "화면", "자세히", "천천히", "큰", "작은", "좋은", "편한",
        "안", "막히는", "안막히는", "무료", "유료", "고속도로", "국도", "추천", "다음", "이전", "원래", "평소",
    )
    /** 앱 이름이나 이어 말한 명령이 섞인 말은 목적지가 아니다. */
    private val NOT_PLACE_PART = Regex("카카오|네이버|구글|티맵|T맵|tmap|원내비|아이나비|지도|내비|네비|켜고|열고|끄고|하고", RegexOption.IGNORE_CASE)
    private val VAGUE_PLACE = setOf("여기", "거기", "저기", "그곳", "이곳", "저곳", "그", "이", "저", "집", "회사", "어디", "다음", "목적지", "그쪽")

    private val WEATHER = Regex("^(?:오늘|내일)?(?:의)?날씨(?:가|는|좀)?(?:어때|어떄|어떤가요|어떻게돼|알려$P|검색해$P)?\\??$")
    private val SEARCH = Regex(
        "^(?:(유튜브|지도|네이버 지도|네이버지도|카카오맵|구글 지도|구글지도|인터넷|웹|네이버|구글)\\s*(?:에서|으로|로)\\s*)?(.+?)\\s*(?:을|를|좀)?\\s*(검색|찾아|검색해|찾아봐)(?:해)?$TP$",
    )
}

/** 이어 말한 명령 나누기("카톡 열고 볼륨 올려" → "카톡 열어", "볼륨 올려"). */
internal object Chain {

    /** 이어 주는 낱말("그리고", "그 다음에"). */
    private val JOINERS = Regex("\\s*(?:,|그리고|그\\s*다음에?|그러고\\s*나서|하고\\s*나서|다음에)\\s+")

    /**
     * "~고"로 끝나는 말을 시키는 말로 바꾸는 표. 줄기 끝에 맞춰 바꾼다(긴 것부터).
     * 표에 없는 "~고"(달라고·늦는다고처럼 남의 말을 옮기는 말)는 나누지 않는다.
     */
    private val STEMS = listOf(
        "올리" to "올려", "내리" to "내려", "줄이" to "줄여", "높이" to "높여", "낮추" to "낮춰", "키우" to "키워",
        "멈추" to "멈춰", "맞추" to "맞춰", "누르" to "눌러", "넘기" to "넘겨", "보이" to "보여", "띄우" to "띄워",
        "잠그" to "잠가", "알리" to "알려", "열" to "열어", "켜" to "켜", "끄" to "꺼", "틀" to "틀어", "걸" to "걸어",
        "보내" to "보내", "찾" to "찾아", "닫" to "닫아", "찍" to "찍어", "하" to "해", "주" to "줘", "가" to "가",
    )

    fun split(text: String): List<String>? {
        val pieces = ArrayList<String>()
        for (chunk in text.split(JOINERS)) {
            val words = chunk.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (words.isEmpty()) return null
            var current = ArrayList<String>()
            words.forEachIndexed { i, w ->
                val turned = if (i < words.lastIndex && w.length >= 2 && w.endsWith("고")) imperative(w.dropLast(1)) else null
                if (turned != null) {
                    current += turned
                    pieces += current.joinToString(" ")
                    current = ArrayList()
                } else {
                    current += w
                }
            }
            if (current.isEmpty()) return null
            pieces += current.joinToString(" ")
        }
        return pieces.takeIf { it.size >= 2 }
    }

    private fun imperative(stem: String): String? {
        val (from, to) = STEMS.firstOrNull { stem.endsWith(it.first) } ?: return null
        return stem.dropLast(from.length) + to
    }
}
