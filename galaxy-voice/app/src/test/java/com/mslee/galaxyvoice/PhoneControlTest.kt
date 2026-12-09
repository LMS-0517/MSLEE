package com.mslee.galaxyvoice

import com.mslee.galaxyvoice.FakeLlm.Companion.call
import com.mslee.galaxyvoice.FakeLlm.Companion.say
import com.mslee.galaxyvoice.core.action.AppIndex
import com.mslee.galaxyvoice.core.action.MediaAction
import com.mslee.galaxyvoice.core.action.VolumeChange
import com.mslee.galaxyvoice.core.agent.AgentConfig
import com.mslee.galaxyvoice.core.agent.AgentLoop
import com.mslee.galaxyvoice.core.agent.CommandRecord
import com.mslee.galaxyvoice.core.agent.CommandRunner
import com.mslee.galaxyvoice.core.agent.Exchange
import com.mslee.galaxyvoice.core.agent.FastCommand
import com.mslee.galaxyvoice.core.agent.FastCommands
import com.mslee.galaxyvoice.core.agent.Status
import com.mslee.galaxyvoice.core.agent.ToolDefs
import com.mslee.galaxyvoice.core.safety.SafetyPolicy
import com.mslee.galaxyvoice.core.screen.Bounds
import com.mslee.galaxyvoice.core.screen.ScreenSnapshot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

/** 화면 사진, 소리 상태, 미디어 키 — 글로 된 화면만으로는 알 수 없던 것들. */
class PhoneControlTest {
    private val player = screenOf(
        "com.instagram.android", "Instagram",
        label("저장된 오디오"),
        icon(desc = "재생"),
        button("공유"),
    )
    private val bank = screenOf("viva.republica.toss", "토스", label("잔액 1,234,567원"), button("송금"))
    private val nowPlaying = screenOf(
        "com.instagram.android", "Instagram",
        label("저장된 오디오"), label("재생 중"),
        icon(desc = "일시정지"),
        button("공유"),
    )
    private val screens = mapOf("player" to player, "bank" to bank, "playing" to nowPlaying)
    private val apps = AppIndex(TEST_APPS)
    private val now = "2026년 12월 8일 화요일 오후 2시 0분"

    private fun id(screen: ScreenSnapshot, labelPart: String) = screen.elements.first { it.label.contains(labelPart) }.id

    private suspend fun run(llm: FakeLlm, phone: FakePhone, config: AgentConfig = AgentConfig(), soundWas: Boolean = false) =
        AgentLoop(llm, phone, FakeUser(), SafetyPolicy(), config).run("저장된 오디오 틀어줘", apps, now, soundWas = soundWas)

    @Test
    fun `눌렀는데 글로 된 화면이 그대로면 화면 사진을 함께 보낸다`() = runTest {
        val llm = FakeLlm(listOf(call(ToolDefs.TAP, "element_id" to id(player, "재생"), "purpose" to "재생"), say("확인했습니다.")))
        val phone = FakePhone(screens, "player").apply { photo = "JPEG" }
        run(llm, phone)

        val result = llm.toolResults.single().single()
        assertEquals("JPEG", result.imageJpeg)
        assertFalse(result.isError)
        assertTrue(result.content.contains("글로 된 화면에는 달라진 것이 없습니다"))
        assertTrue(result.content.contains("화면 사진을 함께 보냅니다"))
        // 사진에는 누를 수 있는 요소의 번호가 그려진다.
        assertTrue(phone.looks.single().contains(id(player, "재생")))
    }

    @Test
    fun `누른 뒤 소리가 나기 시작하면 성공으로 알리고 다시 누르게 하지 않는다`() = runTest {
        val llm = FakeLlm(listOf(call(ToolDefs.TAP, "element_id" to id(player, "재생"), "purpose" to "재생"), say("재생했습니다.")))
        val phone = FakePhone(screens, "player") { action ->
            if (action == "tap:재생") playing = true
            null
        }.apply {
            photo = "JPEG"
            playing = false
        }
        run(llm, phone)

        assertTrue(llm.userMessages.single().contains("[소리] 재생 중인 소리 없음"))
        val result = llm.toolResults.single().single()
        assertTrue(result.content.contains("소리 재생이 시작되었습니다"))
        assertTrue(result.content.contains("[소리] 지금 폰에서 소리가 재생되고 있습니다"))
        assertFalse(result.content.contains("달라진 것이 없습니다"))
        assertNull(result.imageJpeg)
        assertTrue(phone.looks.isEmpty())
    }

    @Test
    fun `듣느라 잠깐 멈춘 음악을 재생 중이 아니라고 알리지 않는다`() = runTest {
        val quiet = FakeLlm(listOf(say("네.")))
        run(quiet, FakePhone(screens, "player").apply { playing = false }, soundWas = true)
        assertTrue(quiet.userMessages.single().contains("듣기 직전까지 소리가 재생되고 있었습니다"))
        assertFalse(quiet.userMessages.single().contains("재생 중인 소리 없음"))

        // 소리 상태를 알 수 없는 폰에서는 [소리] 줄을 넣지 않는다.
        val unknown = FakeLlm(listOf(say("네.")))
        run(unknown, FakePhone(screens, "player"))
        assertFalse(unknown.userMessages.single().contains("[소리]"))
    }

    @Test
    fun `눌러도 반응이 없던 자리를 다시 누르면 직접 터치한다`() = runTest {
        val play = id(player, "재생")
        val llm = FakeLlm(
            listOf(
                call(ToolDefs.TAP, "element_id" to play, "purpose" to "재생", "method" to "click"),
                call(ToolDefs.LOOK, "reason" to "눌렸는지 확인"),
                call(ToolDefs.TAP, "element_id" to play, "purpose" to "재생", "method" to "click"),
                call(ToolDefs.TAP, "element_id" to id(nowPlaying, "공유"), "purpose" to "공유", "method" to "click"),
                call(ToolDefs.TAP, "element_id" to id(nowPlaying, "공유"), "purpose" to "공유", "method" to "touch"),
                say("눌렀습니다."),
            ),
        )
        val phone = FakePhone(screens, "player") { action -> if (action == "touch:재생") "playing" else null }
        phone.photo = "JPEG"
        val out = AgentLoop(llm, phone, FakeUser(), SafetyPolicy(), AgentConfig())
            .run("저장된 오디오 틀어줘", apps, now)
        assertEquals(Status.DONE, out.status)
        // 같은 자리를 다시 누를 때는 시키지 않아도 직접 터치로 바꾸고, 화면이 바뀐 뒤에는 보통 방식으로 돌아간다.
        assertEquals(listOf("tap:재생", "touch:재생", "tap:공유", "touch:공유"), phone.actions)
        assertTrue(llm.toolResults[2].single().content.contains("직접 터치해 눌렀습니다"))
        assertFalse(llm.toolResults[2].single().content.contains("달라진 것이 없습니다"))
    }

    @Test
    fun `look은 화면 사진을 돌려주고 한도와 설정을 지킨다`() = runTest {
        val two = listOf(call(ToolDefs.LOOK, "reason" to "버튼 확인"), call(ToolDefs.LOOK, "reason" to "다시"), say("봤습니다."))

        val llm = FakeLlm(two)
        val phone = FakePhone(screens, "player").apply { photo = "JPEG" }
        val out = run(llm, phone, AgentConfig(maxLooks = 1))
        assertEquals(Status.DONE, out.status)
        assertEquals("JPEG", llm.toolResults[0].single().imageJpeg)
        assertFalse(llm.toolResults[0].single().isError)
        assertTrue(llm.toolResults[1].single().isError) // 한도를 넘음
        assertNull(llm.toolResults[1].single().imageJpeg)
        assertEquals(1, phone.looks.size)

        // 설정에서 껐으면 찍지 않는다.
        val off = FakeLlm(two)
        val offPhone = FakePhone(screens, "player").apply { photo = "JPEG" }
        run(off, offPhone, AgentConfig(maxLooks = 0))
        assertTrue(off.toolResults[0].single().isError)
        assertTrue(offPhone.looks.isEmpty())

        // 사진을 찍을 수 없는 폰이면 실패로 알린다.
        val none = FakeLlm(two)
        run(none, FakePhone(screens, "player"))
        assertTrue(none.toolResults[0].single().isError)
        assertNull(none.toolResults[0].single().imageJpeg)
    }

    @Test
    fun `은행 앱 화면은 사진으로도 찍지 않는다`() = runTest {
        val llm = FakeLlm(listOf(call(ToolDefs.LOOK, "reason" to "잔액"), say("이 앱은 안전을 위해 조작하지 않습니다.")))
        val phone = FakePhone(screens, "bank").apply { photo = "JPEG" }
        run(llm, phone)
        val result = llm.toolResults.single().single()
        assertTrue(result.isError)
        assertNull(result.imageJpeg)
        assertTrue(phone.looks.isEmpty())
        assertFalse(result.content.contains("1,234,567"))
    }

    @Test
    fun `Claude도 미디어 키를 쓸 수 있다`() = runTest {
        val llm = FakeLlm(listOf(call(ToolDefs.MEDIA, "action" to "next"), call(ToolDefs.MEDIA, "action" to "shuffle"), say("다음 곡으로 넘겼습니다.")))
        val phone = FakePhone(screens, "player")
        val out = run(llm, phone)
        assertEquals(listOf("media:next"), phone.actions)
        assertFalse(llm.toolResults[0].single().isError)
        assertFalse(llm.toolResults[0].single().content.contains("달라진 것이 없습니다"))
        assertTrue(llm.toolResults[1].single().isError)
        assertEquals("media next", out.trace.first().action)
        assertTrue(llm.tools.any { it.name == ToolDefs.MEDIA } && llm.tools.any { it.name == ToolDefs.LOOK })
    }

    // 웹 화면 아래쪽에 팝업이 떠 있고, 그 닫기 ✕는 화면 요소로 잡히지 않는다(쿠팡 윙 같은 모바일 웹).
    private val popup = screenOf(
        "com.android.chrome", "Chrome",
        FakeNode(className = "android.widget.TextView", text = "공지사항: 정산 일정 안내", bounds = Bounds(0, 1500, 1080, 1700)),
        FakeNode(
            className = "android.widget.Button", text = "결제하기", isClickable = true,
            bounds = Bounds(0, 2000, 1080, 2200),
        ),
    )
    private val closed = screenOf("com.android.chrome", "Chrome", label("판매자 홈"))
    private val webScreens = mapOf("popup" to popup, "closed" to closed)

    @Test
    fun `요소로 잡히지 않는 팝업 닫기는 사진 좌표로 터치한다`() = runTest {
        val llm = FakeLlm(
            listOf(
                call(ToolDefs.LOOK, "reason" to "팝업 닫기 버튼 찾기"),
                call(ToolDefs.TAP_POINT, "x" to 600, "y" to 700, "purpose" to "공지 팝업 닫기"),
                say("팝업을 닫았습니다."),
            ),
        )
        val phone = FakePhone(webScreens, "popup") { action -> if (action.startsWith("point:")) "closed" else null }
        phone.photo = "JPEG"
        phone.scale = 0.5f // 사진은 화면의 절반 크기
        val out = AgentLoop(llm, phone, FakeUser(), SafetyPolicy(), AgentConfig()).run("팝업 닫아 줘", apps, now)
        assertEquals(Status.DONE, out.status)
        // 사진 좌표 (600, 700) → 화면 좌표 (1200, 1400)
        assertEquals(listOf("point:1200,1400"), phone.actions)
        assertFalse(llm.toolResults[1].single().isError)
        assertTrue(llm.toolResults[1].single().content.contains("판매자 홈"))
    }

    @Test
    fun `사진 없이 또는 사진 뒤에 다른 동작을 했으면 좌표 터치를 하지 않는다`() = runTest {
        val noPhoto = FakeLlm(listOf(call(ToolDefs.TAP_POINT, "x" to 10, "y" to 10, "purpose" to "닫기"), say("못 했습니다.")))
        val phone = FakePhone(webScreens, "popup").apply { photo = "JPEG" }
        AgentLoop(noPhoto, phone, FakeUser(), SafetyPolicy(), AgentConfig()).run("팝업 닫아 줘", apps, now)
        assertTrue(noPhoto.toolResults[0].single().isError)
        assertTrue(phone.actions.isEmpty())

        val stale = FakeLlm(
            listOf(
                call(ToolDefs.LOOK, "reason" to "보기"),
                call(ToolDefs.SCROLL, "direction" to "down", "element_id" to 0),
                call(ToolDefs.TAP_POINT, "x" to 10, "y" to 10, "purpose" to "닫기"),
                say("못 했습니다."),
            ),
        )
        val phone2 = FakePhone(webScreens, "popup").apply { photo = "JPEG" }
        AgentLoop(stale, phone2, FakeUser(), SafetyPolicy(), AgentConfig()).run("팝업 닫아 줘", apps, now)
        assertTrue(stale.toolResults[2].single().isError)
        assertEquals(listOf("scroll:down"), phone2.actions)
    }

    @Test
    fun `좌표가 결제 버튼 위이거나 목적이 민감하면 확인받는다`() = runTest {
        // 결제하기 버튼 영역 안쪽 — 사용자가 거절하면 누르지 않는다.
        val onPay = FakeLlm(
            listOf(
                call(ToolDefs.LOOK, "reason" to "보기"),
                call(ToolDefs.TAP_POINT, "x" to 500, "y" to 2100, "purpose" to "팝업 닫기"),
                say("하지 않았습니다."),
            ),
        )
        val user = FakeUser(confirmAnswer = false)
        val phone = FakePhone(webScreens, "popup").apply { photo = "JPEG" }
        AgentLoop(onPay, phone, user, SafetyPolicy(), AgentConfig()).run("팝업 닫아 줘", apps, now)
        assertEquals(1, user.confirms.size)
        assertTrue(phone.actions.isEmpty())

        // 요소가 없는 자리라도 목적 문장이 결제면 확인받고, 승인하면 누른다.
        val byPurpose = FakeLlm(
            listOf(
                call(ToolDefs.LOOK, "reason" to "보기"),
                call(ToolDefs.TAP_POINT, "x" to 500, "y" to 300, "purpose" to "광고 상품 결제"),
                say("했습니다."),
            ),
        )
        val yes = FakeUser(confirmAnswer = true)
        val phone2 = FakePhone(webScreens, "popup").apply { photo = "JPEG" }
        AgentLoop(byPurpose, phone2, yes, SafetyPolicy(), AgentConfig()).run("결제해 줘", apps, now)
        assertEquals(1, yes.confirms.size)
        assertEquals(listOf("point:500,300"), phone2.actions)
    }
}

class MediaCommandTest {
    private val apps = AppIndex(TEST_APPS)
    private val now = LocalDateTime.of(2026, 12, 8, 14, 0)
    private val home = mapOf("home" to screenOf("launcher", "홈", button("앱스")))

    private fun parse(text: String) = FastCommands.parse(text, apps, now)

    @Test
    fun `곡 넘기기와 멈추기는 바로 알아듣는다`() {
        for (t in listOf("다음 곡", "다음 곡으로 넘겨줘", "다음 노래 틀어줘", "다음 노래", "노래 넘겨줘")) {
            assertEquals(t, FastCommand.Media(MediaAction.NEXT), parse(t))
        }
        for (t in listOf("이전 곡", "이전 노래 틀어줘", "앞 곡으로 돌아가줘")) {
            assertEquals(t, FastCommand.Media(MediaAction.PREVIOUS), parse(t))
        }
        for (t in listOf("음악 멈춰", "노래 꺼줘", "일시정지", "일시정지 해줘", "재생 멈춰줘", "영상 정지")) {
            assertEquals(t, FastCommand.Media(MediaAction.PAUSE), parse(t))
        }
        for (t in listOf("노래 다시 틀어줘", "음악 계속 재생해줘", "다시 재생해줘", "음악 틀어줘")) {
            assertEquals(t, FastCommand.Media(MediaAction.PLAY), parse(t))
        }
    }

    @Test
    fun `다른 뜻의 말은 미디어 명령으로 잡지 않는다`() {
        assertEquals(FastCommand.Stop, parse("그만"))
        assertEquals(FastCommand.Volume(VolumeChange.MUTE), parse("소리 꺼줘"))
        for (t in listOf("재생", "다음", "넘겨", "유튜브에서 노래 틀어줘", "아이유 노래 틀어줘", "다음 곡 제목이 뭐야", "이전 화면으로 가줘")) {
            assertFalse(t, parse(t) is FastCommand.Media)
        }
    }

    @Test
    fun `다음 곡은 Claude 없이 미디어 키로 넘기고 말로 방해하지 않는다`() = runTest {
        val phone = FakePhone(home, "home", TEST_APPS)
        val record = CommandRunner(phone, FakeUser(), SafetyPolicy(), { null }).run("갤럭시야 다음 곡")
        assertEquals(listOf("media:next"), phone.actions)
        assertEquals(Status.DONE, record.status)
        assertEquals(CommandRecord.Kind.FAST, record.kind)
        assertEquals("", record.spoken)
    }

    @Test
    fun `미디어 키가 먹지 않으면 Claude가 이어서 한다`() = runTest {
        val phone = FakePhone(home, "home", TEST_APPS).apply { failNext = true }
        val llm = FakeLlm(listOf(call(ToolDefs.OPEN_APP, "app_name" to "YouTube Music"), say("유튜브 뮤직을 열었습니다.")))
        val record = CommandRunner(phone, FakeUser(), SafetyPolicy(), { llm }).run("음악 틀어줘")
        assertEquals(listOf("media:play", "open:com.google.android.apps.youtube.music"), phone.actions)
        assertEquals(Status.DONE, record.status)
        assertEquals(CommandRecord.Kind.AGENT, record.kind)
        assertTrue(record.trace.first().action.contains("미디어 키"))

        // API 키가 없으면 넘길 곳이 없으니 이유를 말해 준다.
        val alone = FakePhone(home, "home", TEST_APPS).apply { failNext = true }
        val failed = CommandRunner(alone, FakeUser(), SafetyPolicy(), { null }).run("음악 틀어줘")
        assertEquals(Status.ERROR, failed.status)
        assertTrue(failed.spoken.isNotBlank())
        assertFalse(failed.spoken.contains("API"))
    }
}

class IgnoreTest {
    private val home = mapOf("home" to screenOf("launcher", "홈", button("앱스")))
    private val before = listOf(Exchange("카톡 열어", "카카오톡 열었습니다."))

    @Test
    fun `이어 듣다가 들린 혼잣말은 대꾸하지 않고 넘긴다`() = runTest {
        val llm = FakeLlm(listOf(say("(무시)")))
        val record = CommandRunner(FakePhone(home, "home", TEST_APPS), FakeUser(), SafetyPolicy(), { llm })
            .run("감동을 바꿔야겠다", history = before)
        assertTrue(record.ignored)
        assertEquals("", record.spoken)
        assertEquals(Status.DONE, record.status)
        assertTrue(llm.system.contains("(무시)"))
    }

    @Test
    fun `버튼을 눌러 직접 시킨 첫 명령은 무시하지 않고 다시 묻는다`() = runTest {
        val llm = FakeLlm(listOf(say("(무시)")))
        val record = CommandRunner(FakePhone(home, "home", TEST_APPS), FakeUser(), SafetyPolicy(), { llm }).run("감동을 바꿔야겠다")
        assertFalse(record.ignored)
        assertTrue(record.spoken.contains("다시"))
    }

    @Test
    fun `평소의 답은 그대로 읽는다`() = runTest {
        val llm = FakeLlm(listOf(say("지금은 오후 두 시입니다.")))
        val record = CommandRunner(FakePhone(home, "home", TEST_APPS), FakeUser(), SafetyPolicy(), { llm })
            .run("지금 몇 시야", history = before)
        assertFalse(record.ignored)
        assertEquals("지금은 오후 두 시입니다.", record.spoken)
    }

}
