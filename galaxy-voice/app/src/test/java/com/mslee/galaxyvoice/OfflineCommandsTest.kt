package com.mslee.galaxyvoice

import com.mslee.galaxyvoice.FakeLlm.Companion.say
import com.mslee.galaxyvoice.core.action.AppIndex
import com.mslee.galaxyvoice.core.action.Contact
import com.mslee.galaxyvoice.core.action.Direction
import com.mslee.galaxyvoice.core.action.GlobalAction
import com.mslee.galaxyvoice.core.action.SettingsPage
import com.mslee.galaxyvoice.core.agent.Chain
import com.mslee.galaxyvoice.core.agent.CommandRecord
import com.mslee.galaxyvoice.core.agent.CommandRunner
import com.mslee.galaxyvoice.core.agent.FastCommand
import com.mslee.galaxyvoice.core.agent.FastCommands
import com.mslee.galaxyvoice.core.agent.InfoKind
import com.mslee.galaxyvoice.core.agent.LlmClient
import com.mslee.galaxyvoice.core.agent.Party
import com.mslee.galaxyvoice.core.agent.Redact
import com.mslee.galaxyvoice.core.agent.SearchTarget
import com.mslee.galaxyvoice.core.agent.Shortcut
import com.mslee.galaxyvoice.core.agent.Shortcuts
import com.mslee.galaxyvoice.core.agent.Status
import com.mslee.galaxyvoice.core.safety.Category
import com.mslee.galaxyvoice.core.safety.SafetyPolicy
import com.mslee.galaxyvoice.core.screen.ScreenSnapshot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

/** v0.2.0: AI 없이 되는 명령(전화·문자·길찾기·검색·설정·캡처·넘기기·정보·도움말), 이어 말하기, 자주 쓰는 동작. */
class OfflineCommandsTest {
    private val apps = AppIndex(TEST_APPS)
    private val now = LocalDateTime.of(2026, 12, 8, 14, 5, 0)

    private fun parse(text: String) = FastCommands.parse(text, apps, now)

    private val home = mapOf("home" to ScreenSnapshot("com.sec.android.app.launcher", "홈", emptyList()))
    private fun phone() = FakePhone(home, "home", TEST_APPS)
    private val noLlm: () -> LlmClient? = { error("AI 없이 되는 명령은 Claude를 부르면 안 된다") }

    private fun runner(phone: FakePhone, user: FakeUser = FakeUser(), shortcuts: List<Shortcut> = emptyList(), llm: () -> LlmClient? = noLlm) =
        CommandRunner(phone, user, SafetyPolicy(), llm, now = { now }, shortcuts = { shortcuts })

    // ───────── 해석: 되어야 하는 말 ─────────

    @Test
    fun `전화 명령을 알아듣는다`() {
        assertEquals(FastCommand.Call(Party.Name("엄마")), parse("엄마한테 전화해 줘"))
        assertEquals(FastCommand.Call(Party.Name("김과장")), parse("김과장에게 전화 걸어"))
        assertEquals(FastCommand.Call(Party.Name("엄마")), parse("엄마한테 전화"))
        assertEquals(FastCommand.Call(Party.Name("아빠")), parse("아빠 전화 좀 걸어줘"))
        assertEquals(FastCommand.Call(Party.Number("01012345678")), parse("010-1234-5678로 전화해"))
        assertEquals(FastCommand.Call(Party.Number("01012345678")), parse("01012345678 전화 걸어"))
        assertEquals(FastCommand.Call(Party.Name("엄마")), parse(FastCommands.stripWakeName("갤럭시야 엄마한테 전화해")))
    }

    @Test
    fun `문자 명령을 알아듣는다`() {
        assertEquals(FastCommand.Sms(Party.Name("엄마"), "늦는다"), parse("엄마한테 늦는다고 문자 보내"))
        assertEquals(FastCommand.Sms(Party.Name("김과장"), "10분 늦습니다"), parse("김과장에게 10분 늦습니다라고 문자 보내줘"))
        assertEquals(FastCommand.Sms(Party.Name("엄마"), ""), parse("엄마한테 문자 보내"))
        assertEquals(FastCommand.Sms(Party.Name("엄마"), "도착했어"), parse("엄마한테 문자 보내 도착했어"))
        assertEquals(FastCommand.Sms(Party.Number("01012345678"), "확인"), parse("010-1234-5678로 확인이라고 문자 보내"))
    }

    @Test
    fun `길찾기와 검색을 알아듣는다`() {
        assertEquals(FastCommand.Navigate("강남역"), parse("강남역 가는 길 알려줘"))
        assertEquals(FastCommand.Navigate("부산역"), parse("부산역까지 길찾기"))
        assertEquals(FastCommand.Navigate("서울역"), parse("서울역으로 안내해 줘"))
        assertEquals(FastCommand.Navigate("해운대"), parse("해운대 내비 켜줘"))
        assertEquals(FastCommand.Search(SearchTarget.YOUTUBE, "아이유 노래"), parse("유튜브에서 아이유 노래 검색해줘"))
        assertEquals(FastCommand.Search(SearchTarget.WEB, "고양이"), parse("고양이 검색해"))
        assertEquals(FastCommand.Search(SearchTarget.MAP, "근처 카페"), parse("지도에서 근처 카페 찾아줘"))
        assertEquals(FastCommand.Search(SearchTarget.WEB, "환율"), parse("네이버에서 환율 검색"))
        assertEquals(FastCommand.Search(SearchTarget.WEB, "오늘 날씨"), parse("오늘 날씨 어때"))
    }

    @Test
    fun `설정 화면, 캡처, 넘기기, 정보, 도움말을 알아듣는다`() {
        assertEquals(FastCommand.OpenSettings(SettingsPage.WIFI), parse("와이파이 설정 열어줘"))
        assertEquals(FastCommand.OpenSettings(SettingsPage.BLUETOOTH), parse("블루투스 설정 화면 보여줘"))
        assertEquals(FastCommand.OpenSettings(SettingsPage.WIFI, toggle = "꺼"), parse("와이파이 꺼줘"))
        assertEquals(FastCommand.OpenSettings(SettingsPage.BLUETOOTH, toggle = "켜"), parse("블루투스 켜"))
        assertEquals(FastCommand.Global(GlobalAction.SCREENSHOT), parse("화면 캡처해 줘"))
        assertEquals(FastCommand.Global(GlobalAction.SCREENSHOT), parse("스크린샷"))
        assertEquals(FastCommand.Global(GlobalAction.QUICK_SETTINGS), parse("빠른 설정 열어"))
        assertEquals(FastCommand.Global(GlobalAction.LOCK_SCREEN), parse("화면 잠가줘"))
        assertEquals(FastCommand.ScrollScreen(Direction.DOWN), parse("화면 내려줘"))
        assertEquals(FastCommand.ScrollScreen(Direction.UP), parse("위로 올려"))
        assertEquals(FastCommand.Info(InfoKind.TIME), parse("지금 몇 시야"))
        assertEquals(FastCommand.Info(InfoKind.DATE), parse("오늘 며칠이야"))
        assertEquals(FastCommand.Info(InfoKind.BATTERY), parse("배터리 얼마나 남았어"))
        assertEquals(FastCommand.Help, parse("뭐 할 수 있어?"))
        assertEquals(FastCommand.Help, parse("도움말"))
    }

    // ───────── 해석: 실행하면 안 되는 말 ─────────

    @Test
    fun `하지 말라는 말은 아무것도 실행하지 않는다`() {
        for (text in listOf(
            "전화 걸지 마", "엄마한테 전화하지 마", "문자 보내지 마", "카톡 열지 마", "볼륨 올리지 마",
            "엄마한테 전화 안 해도 돼", "알람 맞추지 말고 그냥 둬", "음악 틀지 마",
        )) {
            assertNull(text, parse(text))
            assertNull(text, FastCommands.parseChain(text, apps, now))
        }
    }

    @Test
    fun `애매하거나 다른 뜻의 말은 잡지 않는다`() {
        for (text in listOf(
            "볼륨 올려 달라고 문자 보내",       // 받는 사람이 없다
            "카톡으로 엄마한테 늦는다고 보내",   // 카톡은 화면을 봐야 한다
            "엄마한테 카톡 보내",
            "다시 전화해",
            "누구한테 전화 왔어",
            "영상통화 걸어",
            "엄마한테 영상통화 해",
            "전화 왔어?",
            "카톡에서 엄마 찾아줘",              // 다른 앱 안에서 찾기
            "집에 가는 길 알려줘",                // 집이 어디인지 모른다
            "내려줘",                              // 무엇을 내릴지 모른다
            "학교로 간다고 문자",                 // 받는 사람이 아니다
        )) {
            val p = parse(text)
            assertFalse("$text → $p", p is FastCommand.Call || p is FastCommand.Sms || p is FastCommand.Navigate || p is FastCommand.Search || p is FastCommand.ScrollScreen)
        }
    }

    @Test
    fun `기존 명령은 그대로 해석한다`() {
        assertTrue(parse("카톡 열어줘") is FastCommand.OpenApp)
        assertTrue(parse("볼륨 올려") is FastCommand.Volume)
        assertTrue(parse("7시에 깨워줘") is FastCommand.SetAlarm)
        assertTrue(parse("설정 열어") is FastCommand.OpenApp || parse("설정 열어") == FastCommand.OpenSettings(SettingsPage.MAIN))
        assertTrue(parse("전송 눌러") is FastCommand.TapLabel)
    }

    // ───────── 이어 말하기 ─────────

    @Test
    fun `이어 말한 명령을 나눈다`() {
        assertEquals(listOf("카톡 열어", "볼륨 올려"), Chain.split("카톡 열고 볼륨 올려"))
        assertEquals(listOf("손전등 켜", "알람 7시에 맞춰"), Chain.split("손전등 켜고 알람 7시에 맞춰"))
        assertEquals(listOf("유튜브 열어", "볼륨 줄여줘"), Chain.split("유튜브 열어 그리고 볼륨 줄여줘"))
        assertNull(Chain.split("엄마한테 늦는다고 문자 보내"))   // "늦는다고"는 나누지 않는다
        assertNull(Chain.split("카톡 열어"))

        val parts = FastCommands.parseChain("카톡 열고 볼륨 올려", apps, now)!!
        assertEquals(2, parts.size)
        assertTrue(parts[0].second is FastCommand.OpenApp)
        assertTrue(parts[1].second is FastCommand.Volume)
        // 하나라도 모르는 명령이면 이어 말하기로 보지 않는다(Claude에게 통째로 넘긴다).
        assertNull(FastCommands.parseChain("카톡 열고 김과장 대화방 들어가", apps, now))
    }

    @Test
    fun `이어 말하기는 차례로 실행하고 실패하면 거기서 멈춘다`() = runTest {
        val phone = phone()
        val r = runner(phone).run("카톡 열고 볼륨 올려")
        assertEquals(Status.DONE, r.status)
        assertEquals(CommandRecord.Kind.FAST, r.kind)
        assertEquals(listOf("open:com.kakao.talk", "volume:UP"), phone.actions.filter { !it.startsWith("settle") })

        val failing = phone().apply { failNext = true }
        val f = runner(failing).run("카톡 열고 볼륨 올려")
        assertEquals(Status.ERROR, f.status)
        assertTrue(f.spoken, f.spoken.startsWith("1번째 ‘카톡 열어’에서 멈췄습니다"))
        assertFalse(failing.actions.contains("volume:UP"))
    }

    // ───────── 전화·문자 실행 (안전) ─────────

    private val people = listOf(
        Contact("엄마", "01011112222", "휴대전화"),
        Contact("김과장", "01033334444", "휴대전화"),
        Contact("김과장", "0212345678", "직장"),
        Contact("이민수", "01055556666", "휴대전화"),
        Contact("이민수 팀장", "01077778888", "휴대전화"),
    )

    @Test
    fun `전화는 확인을 받은 뒤에만 건다`() = runTest {
        val phone = phone().apply { contacts = people }
        val yes = FakeUser(confirmAnswer = true)
        val r = runner(phone, yes).run("엄마한테 전화해")
        assertEquals(Status.DONE, r.status)
        assertEquals(Category.CALL, yes.confirms.single().category)
        assertTrue(phone.actions.contains("call:01011112222"))

        val phone2 = phone().apply { contacts = people }
        val no = FakeUser(confirmAnswer = false)
        val d = runner(phone2, no).run("엄마한테 전화해")
        assertTrue(d.declined)
        assertEquals("전화하지 않았습니다.", d.spoken)
        assertFalse(phone2.actions.any { it.startsWith("call:") })
    }

    @Test
    fun `번호로 말해도 확인을 받는다`() = runTest {
        val phone = phone()
        val no = FakeUser(confirmAnswer = false)
        runner(phone, no).run("010-1234-5678로 전화해")
        assertEquals(1, no.confirms.size)
        assertFalse(phone.actions.any { it.startsWith("call:") })
    }

    @Test
    fun `같은 이름이 여럿이면 되묻고, 휴대전화를 먼저 고른다`() = runTest {
        // 김과장: 휴대전화와 직장 번호 → 휴대전화 하나만 남아 묻지 않는다.
        val phone = phone().apply { contacts = people }
        val user = FakeUser(confirmAnswer = true)
        runner(phone, user).run("김과장한테 전화해")
        assertTrue(user.questions.isEmpty())
        assertTrue(phone.actions.contains("call:01033334444"))

        // "이민수"로 두 사람(이민수, 이민수 팀장)이 찾아지지만 이름이 똑같은 사람이 있으면 그 사람.
        val phone2 = phone().apply { contacts = people }
        runner(phone2, FakeUser(confirmAnswer = true)).run("이민수한테 전화해")
        assertTrue(phone2.actions.contains("call:01055556666"))

        // "민수"로는 두 사람 → 되묻는다.
        val phone3 = phone().apply { contacts = people }
        val asker = FakeUser(confirmAnswer = true, askAnswer = "2번")
        runner(phone3, asker).run("민수한테 전화해")
        assertEquals(1, asker.questions.size)
        assertTrue(phone3.actions.contains("call:01077778888"))
    }

    @Test
    fun `연락처를 읽을 수 없으면 Claude가 화면에서 찾고, Claude도 없으면 번호로 말해 달라고 한다`() = runTest {
        // 연락처 권한은 앱에 없다(삼성 보이스피싱 방지 기능이 설치를 막아서).
        val alone = phone().apply { contacts = null }
        val r = runner(alone, llm = { null }).run("엄마한테 전화해")
        assertEquals(Status.ERROR, r.status)
        assertTrue(r.spoken, r.spoken.contains("번호로"))
        assertFalse(alone.actions.any { it.startsWith("call:") })

        val withAi = phone().apply { contacts = null }
        val llm = FakeLlm(listOf(say("전화 앱을 열었습니다.")))
        val a = runner(withAi, llm = { llm }).run("엄마한테 전화해")
        assertEquals(CommandRecord.Kind.AGENT, a.kind)

        // 번호로 말하면 Claude 없이 전화 화면을 연다(확인 후).
        val byNumber = phone().apply { contacts = null; dialerOnly = true }
        val n = runner(byNumber, FakeUser(confirmAnswer = true)).run("010-1234-5678로 전화해")
        assertTrue(byNumber.actions.contains("call:01012345678"))
        assertTrue(n.spoken.contains("통화 버튼"))
    }

    @Test
    fun `전화 권한이 없으면 전화 화면만 연다`() = runTest {
        val phone = phone().apply { contacts = people; dialerOnly = true }
        val r = runner(phone, FakeUser(confirmAnswer = true)).run("엄마한테 전화해")
        assertEquals(Status.DONE, r.status)
        assertTrue(r.spoken.contains("통화 버튼"))
    }

    @Test
    fun `문자는 작성 화면만 열고 보내지 않는다`() = runTest {
        val phone = phone().apply { contacts = people }
        val r = runner(phone).run("엄마한테 늦는다고 문자 보내")
        assertEquals(Status.DONE, r.status)
        assertEquals(listOf("sms:01011112222:늦는다"), phone.actions)
        assertTrue(r.spoken.contains("보내기를 눌러"))
    }

    @Test
    fun `기록에는 번호를 가려서 남긴다`() = runTest {
        val phone = phone()
        val r = runner(phone, FakeUser(confirmAnswer = true)).run("010-1234-5678로 전화해")
        val text = r.trace.joinToString { it.action + it.result }
        assertFalse(text, text.contains("01012345678"))
        assertTrue(text, text.contains("5678"))
    }

    // ───────── 지도·검색·설정·정보 실행 ─────────

    @Test
    fun `길찾기는 깔린 지도 앱으로 연다`() = runTest {
        val phone = phone()   // TEST_APPS에는 카카오맵이 있다
        val r = runner(phone).run("강남역 가는 길 알려줘")
        assertEquals(Status.DONE, r.status)
        assertEquals(listOf("uri:net.daum.android.map:kakaomap://search?q=%EA%B0%95%EB%82%A8%EC%97%AD"), phone.actions)
        assertTrue(r.spoken.contains("길찾기를 눌러"))

        // 지도 앱이 없으면 웹 길찾기.
        val bare = FakePhone(home, "home", TEST_APPS.filter { it.packageName != "net.daum.android.map" })
        runner(bare).run("강남역 길찾기")
        assertTrue(bare.actions.single().startsWith("uri:-:https://www.google.com/maps/dir/?api=1&destination="))
    }

    @Test
    fun `검색, 설정, 캡처, 넘기기, 정보, 도움말을 실행한다`() = runTest {
        val phone = phone()
        // Claude 없이(키 없음): 켜고 끄기도 설정 화면을 열어 준다.
        val r = runner(phone, llm = { null })
        r.run("유튜브에서 아이유 검색해")
        r.run("와이파이 꺼줘")
        r.run("화면 캡처")
        r.run("화면 내려")
        assertEquals(
            listOf(
                "uri:com.google.android.youtube:https://www.youtube.com/results?search_query=%EC%95%84%EC%9D%B4%EC%9C%A0",
                "settings:WIFI", "global:SCREENSHOT", "glide:down:60",
            ),
            phone.actions,
        )
        assertEquals("오후 2시 5분입니다.", r.run("지금 몇 시야").spoken)
        assertEquals("12월 8일 화요일입니다.", r.run("오늘 며칠이야").spoken)
        assertEquals("배터리 80퍼센트입니다.", r.run("배터리 얼마나 남았어").spoken)
        assertTrue(r.run("뭐 할 수 있어").spoken.contains("전화와 문자"))
        assertTrue(r.run("블루투스 켜").spoken.contains("직접 켜 주세요"))
    }

    @Test
    fun `켜고 끄기는 Claude가 있으면 Claude가 직접 한다`() = runTest {
        val phone = phone()
        val llm = FakeLlm(listOf(say("와이파이를 껐습니다.")))
        val r = runner(phone, llm = { llm }).run("와이파이 꺼줘")
        assertEquals(CommandRecord.Kind.AGENT, r.kind)
        assertFalse(phone.actions.contains("settings:WIFI"))
    }

    // ───────── Claude를 쓸 수 없을 때 ─────────

    @Test
    fun `API 키가 없으면 AI 없이 되는 명령을 알려 준다`() = runTest {
        val r = runner(phone(), llm = { null }).run("카톡에서 김과장한테 늦는다고 보내")
        assertEquals(Status.ERROR, r.status)
        assertTrue(r.spoken, r.spoken.contains("API 키"))
        assertTrue(r.spoken, r.spoken.contains("AI 없이"))
    }

    @Test
    fun `기록에 API 키가 섞이지 않는다`() {
        val text = Redact.secrets("401 invalid x-api-key: sk-ant-api03-abcdefghijklmnop for sk-ant-xyz123456")
        assertFalse(text, text.contains("abcdefghijklmnop"))
        assertFalse(text, text.contains("xyz123456"))
    }

    // ───────── 자주 쓰는 동작 ─────────

    @Test
    fun `자주 쓰는 동작은 이름으로 찾고 저장 형식이 되돌려진다`() {
        val all = listOf(Shortcut("출근", listOf("카톡 열어", "볼륨 올려")), Shortcut("잘 자", listOf("손전등 꺼")))
        assertEquals("출근", Shortcuts.match("출근", all)?.name)
        assertEquals("출근", Shortcuts.match("출근 실행해 줘", all)?.name)
        assertEquals("출근", Shortcuts.match("갤럭시야 출근 모드 시작", all)?.name)
        assertEquals("잘 자", Shortcuts.match("잘자", all)?.name)
        assertNull(Shortcuts.match("출근길 알려줘", all))
        assertEquals(all, Shortcuts.decode(Shortcuts.encode(all)))
        assertEquals(emptyList<Shortcut>(), Shortcuts.decode(null))

        assertEquals("이름을 적어 주세요.", Shortcuts.problem(" ", listOf("카톡 열어"), all))
        assertEquals("같은 이름의 동작이 이미 있습니다.", Shortcuts.problem("출근", listOf("카톡 열어"), all))
        assertTrue(Shortcuts.problem("퇴근", listOf("출근"), all)!!.contains("다른 동작"))
        assertNull(Shortcuts.problem("퇴근", listOf("카톡 열어", "볼륨 줄여"), all))
    }

    @Test
    fun `자주 쓰는 동작을 차례로 실행한다`() = runTest {
        val phone = phone()
        val r = runner(phone, shortcuts = listOf(Shortcut("출근", listOf("카톡 열어", "볼륨 올려")))).run("출근")
        assertEquals(Status.DONE, r.status)
        assertEquals(listOf("open:com.kakao.talk", "volume:UP"), phone.actions)
    }

    @Test
    fun `자주 쓰는 동작도 전화 확인을 건너뛰지 않고, 거절하면 거기서 멈춘다`() = runTest {
        val phone = phone().apply { contacts = people }
        val no = FakeUser(confirmAnswer = false)
        val r = runner(phone, no, listOf(Shortcut("엄마", listOf("엄마한테 전화해", "볼륨 올려")))).run("엄마")
        assertEquals(1, no.confirms.size)
        assertTrue(r.declined)
        assertTrue(r.spoken, r.spoken.contains("1번째"))
        assertFalse(phone.actions.any { it.startsWith("call:") })
        assertFalse(phone.actions.contains("volume:UP"))
    }

    @Test
    fun `자주 쓰는 동작이 중간에 실패하면 어디서 멈췄는지 말한다`() = runTest {
        val phone = phone()
        val r = runner(phone, shortcuts = listOf(Shortcut("출근", listOf("볼륨 올려", "없는앱 열어 김과장 방 들어가"))), llm = { null }).run("출근")
        assertEquals(Status.ERROR, r.status)
        assertTrue(r.spoken, r.spoken.startsWith("‘출근’ 2번째"))
    }

    @Test
    fun `이어 말하기로도 전화 확인을 건너뛰지 않는다`() = runTest {
        val phone = phone().apply { contacts = people }
        val no = FakeUser(confirmAnswer = false)
        val r = runner(phone, no).run("볼륨 올리고 엄마한테 전화해")
        assertEquals(1, no.confirms.size)
        assertFalse(phone.actions.any { it.startsWith("call:") })
        assertTrue(r.declined)
    }

    // ───────── 검토에서 찾은 오해석 (다시 생기지 않게) ─────────

    @Test
    fun `혼잣말이나 남의 말을 문자로 보내지 않는다`() {
        for (text in listOf(
            "엄마한테 문자 보내야 돼", "엄마한테 문자 보내야겠다", "엄마한테 문자 보내면 돼", "엄마한테 문자 보내라고 했어",
            "엄마한테 문자 보내는 중", "엄마한테 이 사진 문자로 보내줘",
        )) {
            assertFalse(text, parse(text) is FastCommand.Sms)
        }
        // 뒤에 다른 명령이 이어지면 문자 내용으로 삼지 않는다.
        assertFalse(parse("엄마한테 문자 보내고 전화해") is FastCommand.Sms)
        assertEquals(FastCommand.Sms(Party.Name("엄마"), "고마워"), parse("엄마한테 문자 보내 고마워"))
    }

    @Test
    fun `길이나 안내 방식을 꾸미는 말은 목적지로 보지 않는다`() {
        for (text in listOf(
            "다른 길 알려줘", "빠른 길 찾아줘", "지름길 알려줘", "최단 경로 알려줘", "돌아가는 길 알려줘",
            "아까 그 경로 알려줘", "지금 가는 길", "한국어로 안내해 줘", "음성으로 안내해줘", "소리로 안내해 줘",
            "네이버 지도 길찾기", "위치 켜고 카카오내비 켜",
        )) {
            assertFalse(text, parse(text) is FastCommand.Navigate)
        }
    }

    @Test
    fun `내비 앱 이름은 길찾기가 아니라 앱 열기다`() {
        val withNavi = AppIndex(TEST_APPS + com.mslee.galaxyvoice.core.action.AppEntry("카카오내비", "com.locnall.KimGiSa"))
        val p = FastCommands.parse("카카오내비 켜줘", withNavi, now)
        assertTrue("$p", p is FastCommand.OpenApp)
    }

    @Test
    fun `때나 장소를 사람 이름으로 보지 않는다`() {
        for (text in listOf(
            "나중에 전화해", "다음에 전화해", "회사로 전화해", "집으로 전화해", "학교에 전화해",
            "그냥 전화해", "얼른 전화해", "내일 엄마한테 전화해", "이따 엄마한테 전화해",
        )) {
            assertFalse("$text → ${parse(text)}", parse(text) is FastCommand.Call)
        }
        // 번호 뒤의 "로"는 그대로 된다.
        assertEquals(FastCommand.Call(Party.Number("01012345678")), parse("010-1234-5678로 전화해"))
    }

    @Test
    fun `하지 말라는 말은 다른 음성 후보로 바꿔 실행하지 않는다`() = runTest {
        val phone = phone()
        val r = CommandRunner(phone, FakeUser(), SafetyPolicy(), { null }, now = { now })
            .run("카톡 열지 마", alternatives = listOf("카톡 열어"))
        assertFalse(phone.actions.contains("open:com.kakao.talk"))
        assertTrue(r.status != Status.DONE || phone.actions.isEmpty())
    }

    @Test
    fun `되묻기에 아니라고 하면 아무도 고르지 않는다`() {
        val options = listOf(Contact("이민수", "01011112222"), Contact("이민수 팀장", "01033334444"))
        for (answer in listOf("둘 다 아니야", "하나도 몰라", "이번 거 말고", "취소")) {
            assertNull(answer, com.mslee.galaxyvoice.core.agent.ContactPick.choose(answer, options))
        }
        assertEquals(1, com.mslee.galaxyvoice.core.agent.ContactPick.choose("2번", options))
        assertEquals(0, com.mslee.galaxyvoice.core.agent.ContactPick.choose("첫 번째요", options))
        assertEquals(1, com.mslee.galaxyvoice.core.agent.ContactPick.choose("팀장", options))
    }

    @Test
    fun `금융 앱 화면은 캡처하지 않는다`() = runTest {
        val bank = mapOf("bank" to ScreenSnapshot("viva.republica.toss", "토스", emptyList(), blocked = true))
        val phone = FakePhone(bank, "bank", TEST_APPS)
        val r = runner(phone).run("화면 캡처")
        assertEquals(Status.REFUSED, r.status)
        assertFalse(phone.actions.contains("global:SCREENSHOT"))
    }
}
