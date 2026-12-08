package com.mslee.galaxyvoice

import com.mslee.galaxyvoice.core.action.AppEntry
import com.mslee.galaxyvoice.core.action.AppIndex
import com.mslee.galaxyvoice.core.action.AppMatch
import com.mslee.galaxyvoice.core.action.Key
import com.mslee.galaxyvoice.core.action.VolumeChange
import com.mslee.galaxyvoice.core.agent.FastCommand
import com.mslee.galaxyvoice.core.agent.FastCommands
import com.mslee.galaxyvoice.core.agent.KoreanNumber
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

val TEST_APPS = listOf(
    AppEntry("카카오톡", "com.kakao.talk"),
    AppEntry("카카오맵", "net.daum.android.map"),
    AppEntry("YouTube", "com.google.android.youtube"),
    AppEntry("YouTube Music", "com.google.android.apps.youtube.music"),
    AppEntry("설정", "com.android.settings"),
    AppEntry("Chrome", "com.android.chrome"),
    AppEntry("시계", "com.sec.android.app.clockpackage"),
    AppEntry("Galaxy Store", "com.sec.android.app.samsungapps"),
    AppEntry("Play 스토어", "com.android.vending"),
    AppEntry("토스", "viva.republica.toss"),
    AppEntry("메시지", "com.samsung.android.messaging"),
)

class FastCommandsTest {
    private val apps = AppIndex(TEST_APPS)
    private val afternoon = LocalDateTime.of(2026, 12, 8, 14, 0, 0)

    private fun parse(text: String, now: LocalDateTime = afternoon) = FastCommands.parse(text, apps, now)

    private fun opened(text: String) = (parse(text) as? FastCommand.OpenApp)?.app?.packageName

    @Test
    fun `앱 열기`() {
        assertEquals("com.kakao.talk", opened("카톡 열어줘"))
        assertEquals("com.kakao.talk", opened("카카오톡 앱을 실행해줘"))
        assertEquals("com.google.android.youtube", opened("유튜브 좀 틀어줘"))
        assertEquals("com.google.android.apps.youtube.music", opened("유튜브 뮤직 켜 줘"))
        assertEquals("com.android.settings", opened("설정 열어"))
        assertEquals("com.android.chrome", opened("크롬 실행"))
        assertEquals("com.sec.android.app.clockpackage", opened("알람 열어줘"))
        assertEquals("viva.republica.toss", opened("토스 열어줘"))
    }

    @Test
    fun `호칭은 떼지만 앱 이름의 일부면 떼지 않는다`() {
        assertEquals("com.kakao.talk", opened("갤럭시야, 카톡 열어줘"))
        assertEquals("com.kakao.talk", opened("갤럭시야 카톡 열어줘."))
        assertEquals("com.sec.android.app.samsungapps", opened("갤럭시 스토어 열어줘"))
        assertEquals("", FastCommands.stripWakeName("갤럭시야"))
        assertEquals("갤럭시 스토어 열어줘", FastCommands.stripWakeName("갤럭시 스토어 열어줘"))
    }

    @Test
    fun `대화를 끝내는 말을 알아듣는다`() {
        for (t in listOf(
            "그만", "그만해줘", "취소", "끝", "이제 끝", "됐어", "이제 됐어", "응 됐어", "괜찮아요", "없어", "더 없어",
            "아니", "아니요", "아니 없어", "고마워", "네 고맙습니다", "감사합니다.", "수고했어", "종료", "여기까지",
        )) {
            assertTrue(t, FastCommands.isClosing(t))
        }
        for (t in listOf(
            "그만 보내", "끝까지 내려줘", "카톡 열어줘", "아니 그거 말고 두 번째 거", "없어진 사진 찾아줘",
            "고마워라고 보내줘", "감사합니다라고 입력해줘", "종료 버튼 눌러줘", "됐어라고 답장해", "네", "응", "",
        )) {
            assertFalse(t, FastCommands.isClosing(t))
        }
    }

    @Test
    fun `확실하지 않은 말은 AI에게 넘긴다`() {
        for (text in listOf(
            "와이파이 켜줘",
            "블루투스 꺼줘",
            "유튜브에서 아이유 노래 틀어줘",
            "카톡으로 김과장한테 10분 늦는다고 보내줘",
            "카카오 열어줘",
            "노래 틀어줘",
            "지금 화면에 뭐 있어",
            "타이머 맞춰줘",
            "타이머 취소해줘",
            "알람 다 꺼줘",
            "모레 7시 알람 맞춰줘",
            "알림",
            "",
        )) {
            assertNull(text, parse(text))
        }
    }

    @Test
    fun `이동 키`() {
        for (t in listOf("뒤로", "뒤로 가", "뒤로 가줘", "뒤로가기", "뒤로가기 눌러줘", "이전 화면으로 가줘", "이전")) {
            assertEquals(t, FastCommand.Press(Key.BACK), parse(t))
        }
        for (t in listOf("홈", "홈으로", "홈으로 가줘", "홈 화면", "홈화면으로 이동해줘", "바탕화면으로 가")) {
            assertEquals(t, FastCommand.Press(Key.HOME), parse(t))
        }
        for (t in listOf("최근 앱", "최근 앱 보여줘", "멀티태스킹")) {
            assertEquals(t, FastCommand.Press(Key.RECENTS), parse(t))
        }
        for (t in listOf("알림 보여줘", "알림창 열어", "알림창 내려줘")) {
            assertEquals(t, FastCommand.Press(Key.NOTIFICATIONS), parse(t))
        }
        assertEquals(FastCommand.Stop, parse("그만"))
        assertEquals(FastCommand.Stop, parse("취소해줘"))
    }

    @Test
    fun `볼륨과 손전등`() {
        for (t in listOf("볼륨 올려", "볼륨 올려줘", "소리 좀 키워줘", "소리 크게 해줘", "볼륨을 조금 더 높여 주세요")) {
            assertEquals(t, FastCommand.Volume(VolumeChange.UP), parse(t))
        }
        for (t in listOf("볼륨 내려", "소리 줄여줘", "소리 좀 작게", "볼륨 낮춰줘")) {
            assertEquals(t, FastCommand.Volume(VolumeChange.DOWN), parse(t))
        }
        assertEquals(FastCommand.Volume(VolumeChange.MAX), parse("볼륨 최대로 해줘"))
        assertEquals(FastCommand.Volume(VolumeChange.MAX), parse("소리 최대"))
        assertEquals(FastCommand.Volume(VolumeChange.MUTE), parse("음소거"))
        assertEquals(FastCommand.Volume(VolumeChange.MUTE), parse("소리 꺼줘"))
        assertEquals(FastCommand.Volume(VolumeChange.UNMUTE), parse("음소거 해제해줘"))
        assertEquals(FastCommand.Volume(VolumeChange.UNMUTE), parse("소리 켜줘"))
        assertEquals(FastCommand.Flashlight(true), parse("손전등 켜줘"))
        assertEquals(FastCommand.Flashlight(false), parse("손전등 꺼"))
        assertEquals(FastCommand.Flashlight(false), parse("플래시 좀 꺼줘"))
    }

    @Test
    fun `타이머`() {
        assertEquals(FastCommand.SetTimer(300), parse("5분 타이머 맞춰줘"))
        assertEquals(FastCommand.SetTimer(210), parse("타이머 3분 30초"))
        assertEquals(FastCommand.SetTimer(3600), parse("한 시간 타이머"))
        assertEquals(FastCommand.SetTimer(600), parse("십 분 타이머 시작해줘"))
        assertEquals(FastCommand.SetTimer(5400), parse("1시간 30분 타이머 설정해 줘"))
        assertEquals(FastCommand.SetTimer(45), parse("45초 타이머"))
        assertEquals("3분 30초", FastCommand.SetTimer(210).describe())
        assertEquals("1시간 30분", FastCommand.SetTimer(5400).describe())
    }

    @Test
    fun `알람은 오전 오후와 날짜를 따져 맞춘다`() {
        // 지금은 오후 2시
        assertEquals(FastCommand.SetAlarm(19, 0, false), parse("7시 알람 맞춰줘"))
        assertEquals(FastCommand.SetAlarm(7, 0, true), parse("오전 7시 알람 맞춰줘"))
        assertEquals(FastCommand.SetAlarm(7, 0, true), parse("내일 7시 알람 맞춰줘"))
        assertEquals(FastCommand.SetAlarm(7, 30, true), parse("내일 아침 일곱 시 반에 깨워줘"))
        assertEquals(FastCommand.SetAlarm(15, 30, false), parse("오후 3시 30분 알람"))
        assertEquals(FastCommand.SetAlarm(15, 30, false), parse("오늘 오후 3시 30분에 알람 설정해줘"))
        assertEquals(FastCommand.SetAlarm(18, 30, false), parse("알람 6시 반으로 맞춰줘"))
        assertEquals(FastCommand.SetAlarm(23, 0, false), parse("밤 11시 알람 설정해줘"))
        assertEquals(FastCommand.SetAlarm(0, 0, true), parse("밤 12시에 알람 맞춰 줘"))
        assertEquals(FastCommand.SetAlarm(6, 0, true), parse("새벽 여섯 시에 깨워 줘"))
        assertEquals(FastCommand.SetAlarm(14, 30, false), parse("30분 뒤에 알람 맞춰줘"))
        assertEquals(FastCommand.SetAlarm(16, 0, false), parse("두 시간 후에 깨워줘"))
        assertEquals(FastCommand.SetAlarm(13, 0, true), parse("내일 1시 알람"))
    }

    @Test
    fun `말한 날짜에 맞출 수 없는 알람은 잘못 맞추지 않고 넘긴다`() {
        val earlyMorning = LocalDateTime.of(2026, 12, 8, 6, 0)
        // 시계 앱은 "다음에 오는 7시"로만 맞추므로 오늘 7시가 되어 버린다.
        assertNull(parse("내일 7시 알람 맞춰줘", earlyMorning))
        assertEquals(FastCommand.SetAlarm(7, 0, false), parse("7시 알람 맞춰줘", earlyMorning))
        // 이미 지난 "오늘" 시각
        assertNull(parse("오늘 오전 9시 알람 맞춰줘"))
        assertNull(parse("오늘 25시 알람 맞춰줘"))
    }

    @Test
    fun `알람 시각을 말로 풀어 준다`() {
        assertEquals("내일 오전 7시 30분", FastCommand.SetAlarm(7, 30, true).describe())
        assertEquals("오후 12시", FastCommand.SetAlarm(12, 0, false).describe())
        assertEquals("오전 12시 5분", FastCommand.SetAlarm(0, 5, false).describe())
    }

    @Test
    fun `한국어 수`() {
        assertEquals(7, KoreanNumber.parse("7"))
        assertEquals(7, KoreanNumber.parse("일곱"))
        assertEquals(12, KoreanNumber.parse("열두"))
        assertEquals(35, KoreanNumber.parse("삼십오"))
        assertEquals(10, KoreanNumber.parse("십"))
        assertEquals(15, KoreanNumber.parse("십오"))
        assertEquals(120, KoreanNumber.parse("백이십"))
        assertNull(KoreanNumber.parse("몇"))
        assertNull(KoreanNumber.parse(""))
    }
}

class AppIndexTest {
    private val apps = AppIndex(TEST_APPS)

    private fun found(q: String, strict: Boolean = false) = (apps.find(q, strict) as? AppMatch.Found)?.app?.packageName

    @Test
    fun `이름과 별칭으로 찾는다`() {
        assertEquals("com.kakao.talk", found("카카오톡"))
        assertEquals("com.kakao.talk", found("카카오 톡"))
        assertEquals("com.kakao.talk", found("카톡"))
        assertEquals("com.google.android.youtube", found("youtube"))
        assertEquals("com.google.android.youtube", found("유튜브"))
        assertEquals("com.android.vending", found("플레이 스토어"))
        assertEquals("com.android.chrome", found("com.android.chrome"))
        assertEquals("com.android.settings", found("설정 앱"))
    }

    @Test
    fun `일부만 말해도 하나뿐이면 찾고 여럿이면 되묻게 한다`() {
        assertEquals("com.sec.android.app.samsungapps", found("galaxy"))
        assertEquals("com.google.android.apps.youtube.music", found("Music"))
        val m = apps.find("카카오")
        assertTrue(m is AppMatch.Ambiguous)
        assertEquals(setOf("카카오톡", "카카오맵"), (m as AppMatch.Ambiguous).candidates.map { it.label }.toSet())
        assertEquals(AppMatch.NotFound, apps.find("넷플릭스"))
        assertEquals(AppMatch.NotFound, apps.find(""))
    }

    @Test
    fun `엄격 모드에서는 정확한 이름과 별칭만 찾는다`() {
        assertEquals("com.kakao.talk", found("카톡", strict = true))
        assertNull(found("galaxy", strict = true))
        assertNull(found("카카오", strict = true))
    }

    @Test
    fun `앱 이름 목록`() {
        assertTrue(apps.labels().containsAll(listOf("카카오톡", "YouTube", "설정")))
    }
}
