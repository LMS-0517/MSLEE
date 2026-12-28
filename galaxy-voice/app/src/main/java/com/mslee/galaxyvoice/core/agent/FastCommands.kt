package com.mslee.galaxyvoice.core.agent

import com.mslee.galaxyvoice.core.action.AppEntry
import com.mslee.galaxyvoice.core.action.AppIndex
import com.mslee.galaxyvoice.core.action.AppMatch
import com.mslee.galaxyvoice.core.action.Direction
import com.mslee.galaxyvoice.core.action.GlobalAction
import com.mslee.galaxyvoice.core.action.Key
import com.mslee.galaxyvoice.core.action.MediaAction
import com.mslee.galaxyvoice.core.action.SettingsPage
import com.mslee.galaxyvoice.core.action.VolumeChange
import java.time.LocalDateTime

/** AI를 거치지 않고 바로 실행하는 명령. */
sealed interface FastCommand {
    data class OpenApp(val app: AppEntry) : FastCommand
    data class Press(val key: Key) : FastCommand
    data class Volume(val change: VolumeChange) : FastCommand
    data class Flashlight(val on: Boolean) : FastCommand

    /** 재생 중인 음악·영상 앱 제어("다음 곡", "음악 멈춰"). 화면과 상관없이 미디어 키로 보낸다. */
    data class Media(val action: MediaAction) : FastCommand

    /** 자동 스크롤("자동 스크롤 해줘"). 멈추라고 할 때까지 몇 초마다 화면을 아래로 넘긴다. */
    data object AutoScroll : FastCommand

    /** @param tomorrow 울리는 때가 내일인지(안내 문장용). 시계 앱에는 시·분만 넘긴다. */
    data class SetAlarm(val hour: Int, val minute: Int, val tomorrow: Boolean) : FastCommand {
        fun describe(): String {
            val ampm = if (hour < 12) "오전" else "오후"
            val h12 = if (hour % 12 == 0) 12 else hour % 12
            val min = if (minute == 0) "" else " ${minute}분"
            return "${if (tomorrow) "내일 " else ""}$ampm ${h12}시$min"
        }
    }

    data class SetTimer(val seconds: Int) : FastCommand {
        fun describe(): String {
            val h = seconds / 3600
            val m = seconds % 3600 / 60
            val s = seconds % 60
            return listOfNotNull(
                if (h > 0) "${h}시간" else null,
                if (m > 0) "${m}분" else null,
                if (s > 0) "${s}초" else null,
            ).joinToString(" ")
        }
    }

    /** 지금 화면에서 이 글자가 적힌 버튼을 누른다("전송 눌러"). 못 찾으면 Claude가 맡는다. */
    data class TapLabel(val label: String) : FastCommand

    data object Stop : FastCommand

    // ---------- v0.2.0: AI 없이 되는 명령 ----------

    /** 전화 걸기. 거는 직전에 반드시 사용자 확인을 받는다. */
    data class Call(val to: Party) : FastCommand

    /** 문자 작성 화면 열기. 보내기는 사용자가 직접 누른다. */
    data class Sms(val to: Party, val body: String) : FastCommand

    /** 지도 앱으로 목적지 열기. */
    data class Navigate(val place: String) : FastCommand

    data class Search(val where: SearchTarget, val query: String) : FastCommand

    /** @param toggle 켜/끄라고 했을 때(앱이 직접 켜고 끌 수 없어 설정 화면만 연다). "켜"/"꺼" 또는 null. */
    data class OpenSettings(val page: SettingsPage, val toggle: String? = null) : FastCommand

    data class Global(val action: GlobalAction) : FastCommand

    /** 화면을 위아래로 한 번 넘기기. */
    data class ScrollScreen(val direction: Direction) : FastCommand

    data class Info(val kind: InfoKind) : FastCommand

    /** "뭐 할 수 있어?" */
    data object Help : FastCommand
}

/** 전화·문자 받는 사람: 번호를 직접 말했거나 연락처 이름을 말했다. */
sealed interface Party {
    data class Number(val digits: String) : Party
    data class Name(val name: String) : Party
}

enum class SearchTarget(val label: String) { WEB("인터넷"), YOUTUBE("유튜브"), MAP("지도") }

enum class InfoKind { TIME, DATE, BATTERY }

/**
 * 자주 쓰는 간단한 한국어 명령을 규칙으로 알아듣는다. 여기서 못 알아들은 말은 null을 돌려주고 AI가 맡는다.
 * 확실할 때만 잡는 것이 원칙이다. 애매하면 AI에게 넘기는 편이 잘못 실행하는 것보다 낫다.
 */
object FastCommands {

    fun parse(raw: String, apps: AppIndex, now: LocalDateTime): FastCommand? {
        val text = clean(raw)
        if (text.isEmpty()) return null
        val tight = text.replace(" ", "")

        if (STOP.matches(tight)) return FastCommand.Stop
        // "전화 걸지 마", "보내지 말고"처럼 하지 말라는 말은 무엇도 실행하지 않는다.
        if (PhoneCommands.isNegative(text)) return null
        if (AUTO_SCROLL.matches(tight)) return FastCommand.AutoScroll
        if (MEDIA_NEXT.matches(tight)) return FastCommand.Media(MediaAction.NEXT)
        if (MEDIA_PREVIOUS.matches(tight)) return FastCommand.Media(MediaAction.PREVIOUS)
        if (MEDIA_PAUSE.matches(tight)) return FastCommand.Media(MediaAction.PAUSE)
        if (MEDIA_PLAY.matches(tight)) return FastCommand.Media(MediaAction.PLAY)
        if (BACK.matches(tight)) return FastCommand.Press(Key.BACK)
        if (HOME.matches(tight)) return FastCommand.Press(Key.HOME)
        if (RECENTS.matches(tight)) return FastCommand.Press(Key.RECENTS)
        if (NOTIFICATIONS.matches(tight)) return FastCommand.Press(Key.NOTIFICATIONS)

        if (VOLUME_MAX.matches(tight)) return FastCommand.Volume(VolumeChange.MAX)
        if (VOLUME_UP.matches(tight)) return FastCommand.Volume(VolumeChange.UP)
        if (VOLUME_DOWN.matches(tight)) return FastCommand.Volume(VolumeChange.DOWN)
        if (UNMUTE.matches(tight)) return FastCommand.Volume(VolumeChange.UNMUTE)
        if (MUTE.matches(tight)) return FastCommand.Volume(VolumeChange.MUTE)

        FLASHLIGHT.matchEntire(tight)?.let { return FastCommand.Flashlight(on = it.groupValues[1] == "켜") }

        if (text.contains("타이머")) parseTimer(text)?.let { return it }
        if (text.contains("알람") || text.contains("깨워")) parseAlarm(text, now)?.let { return it }

        val phone = PhoneCommands.parse(text, tight)
        // "카카오내비 켜줘"처럼 깔린 앱 이름이면 길찾기가 아니라 앱 열기다.
        if (phone is FastCommand.Navigate) parseOpenApp(text, apps)?.let { return it }
        phone?.let { return it }
        parseOpenApp(text, apps)?.let { return it }
        return parseTapLabel(text)
    }

    /**
     * "카톡 열고 볼륨 올려"처럼 두 가지 이상을 이어 말한 명령을 나눈다.
     * 나눈 조각이 모두 AI 없이 되는 명령일 때만 돌려준다. 하나라도 애매하면 null(나누지 않는다).
     */
    fun parseChain(raw: String, apps: AppIndex, now: LocalDateTime): List<Pair<String, FastCommand>>? {
        val text = clean(raw)
        if (text.isEmpty() || PhoneCommands.isNegative(text)) return null
        val parts = Chain.split(text) ?: return null
        if (parts.size !in 2..MAX_CHAIN) return null
        val out = parts.map { part -> part to (parse(part, apps, now) ?: return null) }
        out.forEachIndexed { i, (_, cmd) ->
            when (cmd) {
                // 화면을 보고 고르는 명령, 끝내는 말, 도움말은 이어 말하기에 섞지 않는다.
                is FastCommand.TapLabel, FastCommand.Stop, FastCommand.Help -> return null
                // 뒤에서 계속 도는 일은 맨 끝에만 둘 수 있다.
                FastCommand.AutoScroll -> if (i != out.lastIndex) return null
                else -> Unit
            }
        }
        return out
    }

    /** 이어 말하기로 한 번에 시킬 수 있는 최대 개수. */
    const val MAX_CHAIN = 4

    /**
     * 앞에 붙은 호칭("갤럭시야, …")을 떼어 낸다. 호칭만 말했으면 빈 문자열.
     * "갤럭시 스토어 열어줘"처럼 앱 이름의 일부일 수 있어, "야/아"나 쉼표가 붙은 경우만 호칭으로 본다.
     */
    /** 하지 말라는 말인지("전화 걸지 마"). 이런 말은 다른 음성 후보로 바꿔 실행하지도 않는다. */
    fun isNegative(raw: String): Boolean = PhoneCommands.isNegative(clean(raw))

    fun stripWakeName(raw: String): String = raw.trim().replace(WAKE_NAME, "").trim()

    /**
     * 이어 듣는 중에 들은 말이 "이제 됐어", "고마워", "그만"처럼 대화를 끝내자는 뜻인지.
     * 말 전체가 그런 뜻일 때만 참이다("그만 보내" 같은 명령은 끝내는 말이 아니다).
     */
    fun isClosing(raw: String): Boolean {
        val tight = clean(raw).replace(" ", "")
        return STOP.matches(tight) || CLOSING.matches(tight)
    }

    internal fun clean(raw: String): String =
        stripWakeName(raw).replace(TRAILING_PUNCT, "").replace(SPACES, " ").trim()

    // ---------- 타이머 ----------

    private fun parseTimer(text: String): FastCommand? {
        val m = TIMER.matchEntire(text) ?: return null
        val (h, min, s) = m.destructured
        if (h.isEmpty() && min.isEmpty() && s.isEmpty()) return null
        val hours = if (h.isEmpty()) 0 else KoreanNumber.parse(h) ?: return null
        val minutes = if (min.isEmpty()) 0 else KoreanNumber.parse(min) ?: return null
        val seconds = if (s.isEmpty()) 0 else KoreanNumber.parse(s) ?: return null
        val total = hours * 3600 + minutes * 60 + seconds
        return if (total in 1..86_400) FastCommand.SetTimer(total) else null
    }

    // ---------- 알람 ----------

    private fun parseAlarm(text: String, now: LocalDateTime): FastCommand? {
        ALARM_RELATIVE.matchEntire(text)?.let { m ->
            val n = KoreanNumber.parse(m.groupValues[1]) ?: return null
            val minutes = if (m.groupValues[2] == "시간") n * 60 else n
            if (minutes !in 1 until 24 * 60) return null
            val at = now.plusMinutes(minutes.toLong() + if (now.second >= 30) 1 else 0)
            return FastCommand.SetAlarm(at.hour, at.minute, tomorrow = at.toLocalDate() != now.toLocalDate())
        }
        val m = ALARM_ABSOLUTE.matchEntire(text) ?: ALARM_PREFIXED.matchEntire(text) ?: return null
        val day = m.groupValues[1].ifEmpty { null }
        val ampm = m.groupValues[2].ifEmpty { null }
        val h = KoreanNumber.parse(m.groupValues[3]) ?: return null
        val minute = when {
            m.groupValues[5].isNotEmpty() -> 30
            m.groupValues[4].isNotEmpty() -> KoreanNumber.parse(m.groupValues[4]) ?: return null
            else -> 0
        }
        return resolveAlarm(day, ampm, h, minute, now)
    }

    private fun resolveAlarm(day: String?, ampm: String?, h: Int, minute: Int, now: LocalDateTime): FastCommand? {
        if (minute !in 0..59 || day == "모레") return null
        val hour: Int = when (ampm) {
            "오전", "아침", "새벽" -> when (h) {
                12 -> 0
                in 1..11 -> h
                else -> return null
            }
            "오후", "저녁", "낮", "점심" -> when (h) {
                12 -> 12
                in 1..11 -> h + 12
                in 13..23 -> h
                else -> return null
            }
            "밤" -> when (h) {
                12 -> 0
                in 1..4 -> h
                in 5..11 -> h + 12
                else -> return null
            }
            else -> when {
                h == 24 -> 0
                h == 0 || h in 13..23 -> h
                h !in 1..12 -> return null
                // "내일 7시"는 아침, "내일 3시"는 오후로 본다.
                day == "내일" -> if (h == 12 || h in 5..11) h else h + 12
                else -> nextOccurrence(h, minute, now)
            }
        }
        val target = hour * 60 + minute
        val current = now.hour * 60 + now.minute
        // 시계 앱에는 날짜를 넘길 수 없고 "다음에 오는 그 시각"으로만 맞춰진다.
        // 말한 날짜와 어긋나는 경우는 잘못 맞추지 않도록 AI에게 넘긴다.
        return when (day) {
            "오늘" -> if (target > current) FastCommand.SetAlarm(hour, minute, tomorrow = false) else null
            "내일" -> if (target <= current) FastCommand.SetAlarm(hour, minute, tomorrow = true) else null
            else -> FastCommand.SetAlarm(hour, minute, tomorrow = target <= current)
        }
    }

    /** 오전/오후를 말하지 않았을 때: 지금부터 먼저 오는 쪽을 고른다. */
    private fun nextOccurrence(h: Int, minute: Int, now: LocalDateTime): Int {
        val current = now.hour * 60 + now.minute
        fun wait(hour: Int): Int {
            val d = (hour * 60 + minute - current + 1440) % 1440
            return if (d == 0) 1440 else d
        }
        val am = h % 12
        val pm = am + 12
        return if (wait(am) <= wait(pm)) am else pm
    }

    // ---------- 앱 열기 ----------

    private fun parseOpenApp(text: String, apps: AppIndex): FastCommand? {
        val m = OPEN_APP.matchEntire(text) ?: return null
        val name = m.groupValues[1].trim()
        if (name.isEmpty()) return null
        return (apps.find(name, strict = true) as? AppMatch.Found)?.let { FastCommand.OpenApp(it.app) }
    }

    // ---------- 화면 버튼 누르기 ----------

    private fun parseTapLabel(text: String): FastCommand? {
        val m = TAP_LABEL.matchEntire(text) ?: return null
        val label = m.groupValues[1].trim().removeSuffix("버튼").removeSuffix("단추").trim()
        if (label.isEmpty() || label.length > MAX_LABEL || label in VAGUE) return null
        return FastCommand.TapLabel(label)
    }

    /** 이보다 긴 말은 버튼 이름이 아니라 설명이라 Claude에게 맡긴다. */
    private const val MAX_LABEL = 15

    /** 무엇을 누를지 가리키지 않는 말. 화면을 보고 판단해야 하니 Claude에게 맡긴다. */
    private val VAGUE = setOf("그거", "이거", "저거", "그것", "이것", "저것", "그", "이", "저", "버튼", "아무거나", "다음거", "첫번째", "첫 번째", "맨 위", "맨위")

    // ---------- 규칙 ----------

    /** 문장 끝의 부탁 말투. */
    private const val P = "(?:줘|줘요|주세요|줄래|줄래요|주라|주십시오|봐|봐요|줘봐)?"
    private const val NUM = "([0-9]+|[가-힣]+?)"
    private const val ONUM = "(?:$NUM\\s*"

    private val WAKE_NAME = Regex("^갤럭시(?:(?:야|아)[\\s,.!?~]*|[,.!?~]+\\s*|$)")
    private val TRAILING_PUNCT = Regex("[.!?~…]+$")
    private val SPACES = Regex("\\s+")

    private val STOP = Regex("^(?:그만|그만해|그만둬|멈춰|정지|스톱|중지|중단|취소|취소해)$P$")
    private val CLOSING = Regex(
        "^(?:이제|이젠|응|네|아니|아니야|아니요|아냐)?(?:" +
            "끝|끝이야|끝났어|끝났어요|끝났습니다|끝내|끝내자|이만|여기까지|" +
            "됐어|됐어요|됐습니다|됐다|괜찮아|괜찮아요|괜찮습니다|" +
            "없어|없어요|없습니다|더없어|더없어요|더없습니다|" +
            "고마워|고마워요|고맙습니다|고맙다|감사|감사해|감사해요|감사합니다|땡큐|" +
            "수고했어|수고했어요|수고하셨습니다|잘했어|잘했어요|" +
            "종료|종료해|대화종료|대화끝|아니|아니야|아니요|아냐" +
            ")$P$",
    )
    private val AUTO_SCROLL = Regex(
        "^(?:자동(?:으로)?|계속|알아서)(?:아래로|밑으로|천천히)?(?:스크롤|내려|넘겨|넘기기|내리기)(?:해|시작|시작해|켜|켜기)?$P$",
    )
    private const val SONG = "(?:곡|노래|음악|트랙)"
    private val MEDIA_NEXT = Regex(
        "^(?:다음$SONG(?:으로|로|을|를)?(?:넘겨|넘어가|재생|재생해|틀어|들려|가|바꿔|해)?|$SONG(?:을|를|좀)?(?:넘겨|바꿔|다음으로넘겨))$P$",
    )
    private val MEDIA_PREVIOUS = Regex(
        "^(?:이전|앞|전|아까)$SONG(?:으로|로|을|를)?(?:돌아가|넘겨|재생|재생해|틀어|들려|가|바꿔|해)?$P$",
    )
    private val MEDIA_PAUSE = Regex(
        "^(?:(?:$SONG|재생|영상|동영상)(?:을|를|좀)?(?:잠깐)?(?:멈춰|정지|일시정지|꺼|끄기|중지|스톱|그만)(?:해)?|일시정지(?:해)?|잠깐멈춰)$P$",
    )
    private val MEDIA_PLAY = Regex(
        "^(?:(?:$SONG|영상|동영상)(?:을|를|좀)?(?:다시|계속|이어서)?(?:재생|틀어|켜|들려|시작)(?:해)?|(?:다시|계속|이어서)(?:재생|틀어|들려)(?:해)?)$P$",
    )
    private val BACK = Regex("^(?:뒤로|이전)(?:화면)?(?:으로)?(?:가기?|이동)?(?:눌러|해)?$P$")
    private val HOME = Regex("^(?:홈|홈화면|바탕화면|메인화면)(?:으로|로)?(?:가기?|이동|나가)?(?:해)?$P$")
    private val RECENTS = Regex("^(?:최근앱|최근실행앱|최근사용앱|최근앱목록|멀티태스킹|열린앱)(?:을|를|들)?(?:보여|열어|띄워)?$P$")
    private val NOTIFICATIONS = Regex("^(?:알림|알림창|알림패널|알림센터|알림목록)(?:을|를)?(?:좀)?(?:보여|열어|내려|띄워|확인해)$P$")

    private const val VOL = "(?:볼륨|소리|음량)(?:을|를)?"
    private const val LITTLE = "(?:좀|조금|더|조금더|좀더)?"
    private val VOLUME_MAX = Regex("^$VOL(?:최대|최대로|제일크게|끝까지)(?:올려|키워|높여|해)?$P$")
    private val VOLUME_UP = Regex("^$VOL$LITTLE(?:올려|높여|키워|크게|업)(?:해)?$P$")
    private val VOLUME_DOWN = Regex("^$VOL$LITTLE(?:내려|낮춰|줄여|작게|다운)(?:해)?$P$")
    private val MUTE = Regex("^(?:음소거|무음|소리꺼|소리끄기|볼륨꺼)(?:로)?(?:해)?$P$")
    private val UNMUTE = Regex("^(?:음소거해제|음소거풀어|소리켜)(?:해)?$P$")
    private val FLASHLIGHT = Regex("^(?:손전등|플래시|플래쉬|후레쉬|후레시|후래쉬|라이트)(?:을|를|좀)?(켜|꺼|끄)(?:기)?$P$")

    private val TIMER = Regex(
        "^(?:타이머\\s*)?${ONUM}시간)?\\s*${ONUM}분)?\\s*${ONUM}초)?\\s*(?:짜리|동안|으로|로)?\\s*(?:타이머)?\\s*(?:을|를)?" +
            "\\s*(?:좀\\s*)?(?:맞춰|설정|시작|켜|해|걸어|재|돌려)?(?:해)?\\s*$P$",
    )

    private const val DAY = "(?:(오늘|내일|모레)\\s*)?"
    private const val AMPM = "(?:(오전|오후|아침|저녁|밤|새벽|낮|점심)\\s*)?"
    private const val HOUR_MIN = "$NUM\\s*시\\s*(?:$NUM\\s*분|(반))?"
    private const val SET_VERB = "(?:맞춰|설정|해|울려|켜|걸어)"
    private const val ALARM_TAIL = "\\s*(?:에|으로|로)?\\s*알람\\s*(?:을|를)?\\s*(?:좀\\s*)?$SET_VERB?(?:해)?\\s*$P"
    private const val WAKE_TAIL = "\\s*(?:에)?\\s*(?:좀\\s*)?(?:나\\s*)?깨워\\s*$P"

    private val ALARM_ABSOLUTE = Regex("^$DAY$AMPM$HOUR_MIN(?:$ALARM_TAIL|$WAKE_TAIL)$")
    private val ALARM_PREFIXED = Regex("^알람\\s*(?:을|를)?\\s*$DAY$AMPM$HOUR_MIN\\s*(?:에|으로|로)?\\s*(?:좀\\s*)?$SET_VERB(?:해)?\\s*$P$")
    private val ALARM_RELATIVE = Regex("^$NUM\\s*(시간|분)\\s*(?:뒤|후|있다가|있다|이따)(?:에)?(?:$ALARM_TAIL|$WAKE_TAIL)$")

    private val TAP_LABEL = Regex(
        "^(.+?)\\s*(?:버튼|단추)?\\s*(?:을|를)?\\s*(?:좀\\s*)?" +
            "(?:(?:눌러|클릭|터치|탭)(?:해)?\\s*$P|(?<=버튼|단추))$",
    )

    private val OPEN_APP = Regex(
        "^(.+?)\\s*(?:앱|어플|어플리케이션|애플리케이션)?\\s*(?:을|를|좀)?\\s*" +
            "(?:열어|실행|켜|띄워|틀어|시작|오픈)(?:해|시켜)?\\s*$P$",
    )
}

/** "7", "일곱", "삼십오" 같은 수 표현을 정수로 바꾼다. */
object KoreanNumber {
    private val NATIVE = mapOf(
        "한" to 1, "하나" to 1, "두" to 2, "둘" to 2, "세" to 3, "셋" to 3, "네" to 4, "넷" to 4,
        "다섯" to 5, "여섯" to 6, "일곱" to 7, "여덟" to 8, "아홉" to 9, "열" to 10,
        "열한" to 11, "열하나" to 11, "열두" to 12, "열둘" to 12, "스물" to 20, "스무" to 20, "서른" to 30,
    )
    private val DIGIT = mapOf('일' to 1, '이' to 2, '삼' to 3, '사' to 4, '오' to 5, '육' to 6, '칠' to 7, '팔' to 8, '구' to 9)

    fun parse(raw: String): Int? {
        val s = raw.trim().replace(" ", "")
        if (s.isEmpty()) return null
        s.toIntOrNull()?.let { return it }
        NATIVE[s]?.let { return it }
        return parseSino(s)
    }

    /** 한자어 수(일, 십오, 삼십, 백이십 …). 999까지. */
    private fun parseSino(s: String): Int? {
        var total = 0
        var pending = 0
        var seen = false
        for (c in s) {
            when (c) {
                '백' -> { total += (if (pending == 0) 1 else pending) * 100; pending = 0 }
                '십' -> { total += (if (pending == 0) 1 else pending) * 10; pending = 0 }
                else -> {
                    val d = DIGIT[c] ?: return null
                    if (pending != 0) return null
                    pending = d
                }
            }
            seen = true
        }
        return if (seen) total + pending else null
    }
}
