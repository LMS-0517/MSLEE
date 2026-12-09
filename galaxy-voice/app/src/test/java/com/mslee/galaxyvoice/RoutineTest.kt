package com.mslee.galaxyvoice

import com.mslee.galaxyvoice.FakeLlm.Companion.call
import com.mslee.galaxyvoice.FakeLlm.Companion.say
import com.mslee.galaxyvoice.core.action.AppIndex
import com.mslee.galaxyvoice.core.action.Direction
import com.mslee.galaxyvoice.core.agent.AgentLoop
import com.mslee.galaxyvoice.core.agent.AutoPlay
import com.mslee.galaxyvoice.core.agent.AutoScroll
import com.mslee.galaxyvoice.core.agent.CommandRunner
import com.mslee.galaxyvoice.core.agent.FastCommand
import com.mslee.galaxyvoice.core.agent.FastCommands
import com.mslee.galaxyvoice.core.agent.Routine
import com.mslee.galaxyvoice.core.agent.Routine.Control
import com.mslee.galaxyvoice.core.agent.Status
import com.mslee.galaxyvoice.core.agent.ToolDefs
import com.mslee.galaxyvoice.core.safety.SafetyPolicy
import com.mslee.galaxyvoice.core.screen.Bounds
import com.mslee.galaxyvoice.core.screen.ScreenReader
import com.mslee.galaxyvoice.core.screen.ScreenSnapshot
import com.mslee.galaxyvoice.core.screen.UiNode
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

/** 연속 재생: 줄마다 재생 버튼이 있는 목록(인스타그램 저장된 오디오 같은 화면). */
class AutoPlayTest {
    private val pkg = "com.instagram.android"

    /** 한 줄: 제목, 가수, 오른쪽 끝의 재생 버튼. */
    private fun row(index: Int, title: String, artist: String, tag: String = title): List<UiNode> {
        val y = 200 + index * 150
        return listOf(
            FakeNode(className = "android.widget.TextView", text = title, bounds = Bounds(190, y, 800, y + 60)),
            FakeNode(className = "android.widget.TextView", text = artist, bounds = Bounds(190, y + 60, 800, y + 110)),
            FakeNode(
                className = "android.widget.ImageView", contentDescription = "재생 $tag", viewId = "$pkg:id/play",
                isClickable = true, bounds = Bounds(810, y + 10, 900, y + 100),
            ),
        )
    }

    private fun list(vararg rows: List<UiNode>): ScreenSnapshot {
        val header = FakeNode(className = "android.widget.TextView", text = "저장됨", bounds = Bounds(190, 60, 500, 120))
        val search = FakeNode(className = "android.widget.ImageView", contentDescription = "검색", isClickable = true, bounds = Bounds(700, 50, 790, 140))
        val root = FakeNode(className = "android.view.ViewGroup", bounds = Bounds(0, 0, 1000, 2000), children = listOf(header, search) + rows.flatMap { it })
        return ScreenReader().read(root, pkg, "Instagram")
    }

    private val page1 = list(row(0, "Rocky", "Vince"), row(1, "Et Je Danse", "voxeaa"), row(2, "WONDER", "Tony Ann"))
    private val page2 = list(row(0, "WONDER", "Tony Ann"), row(1, "Raga La", "Krusty"), row(2, "Sea Harmony", "Lora"))
    private val other = screenOf("com.kakao.talk", "카카오톡", button("전송"))

    private fun play(screen: ScreenSnapshot, title: String) = screen.elements.first { it.label == "재생 $title" }

    /** 누르면 몇 번의 확인 동안 소리가 나다가 끝나는 폰. */
    private fun phone(start: String = "page1", onScroll: String? = "page2") =
        FakePhone(mapOf("page1" to page1, "page2" to page2, "other" to other), start) { action ->
            if (action.startsWith("tap:") || action.startsWith("touch:")) soundPolls = 6
            if (action.startsWith("scroll:")) onScroll else null
        }.apply { soundPolls = 0 }

    @Test
    fun `소리가 끝날 때마다 다음 줄을 누르고 화면 끝에서는 넘긴다`() = runTest {
        val phone = phone()
        val auto = AutoPlay.create(phone, SafetyPolicy(), page1, play(page1, "Rocky"), 0, playingNow = false)!!
        assertEquals(3, auto.found)
        val seen = ArrayList<String>()
        val why = auto.run { seen += it.progress }

        assertEquals(
            listOf(
                "tap:재생 Rocky", "tap:재생 Et Je Danse", "tap:재생 WONDER",
                "scroll:down", "tap:재생 Raga La", "tap:재생 Sea Harmony",
                "scroll:down", "scroll:down",
            ),
            phone.actions,
        )
        assertEquals("목록 끝까지 재생했습니다.", why)
        assertEquals(5, auto.played)
        assertTrue(seen.first().contains("Rocky"))
        assertTrue(seen.last().contains("Sea Harmony"))
    }

    @Test
    fun `이미 나오고 있는 곡이면 끝나기를 기다렸다가 다음 줄부터 누른다`() = runTest {
        val phone = phone().apply { soundPolls = 5 }
        val auto = AutoPlay.create(phone, SafetyPolicy(), page1, play(page1, "Et Je Danse"), 0, playingNow = true)!!
        auto.run()
        assertEquals("tap:재생 WONDER", phone.actions.first())
        assertFalse(phone.actions.contains("tap:재생 Et Je Danse"))
    }

    @Test
    fun `듣느라 끊긴 곡은 그 곡부터 다시 튼다`() = runTest {
        val phone = phone() // 소리가 돌아오지 않는다
        val auto = AutoPlay.create(phone, SafetyPolicy(), page1, play(page1, "Et Je Danse"), 0, playingNow = true)!!
        auto.run()
        // 재생 키를 먼저 보내 보고, 그래도 조용하면 그 곡을 다시 누른다.
        assertEquals(listOf("media:play", "tap:재생 Et Je Danse", "tap:재생 WONDER"), phone.actions.take(3))
    }

    @Test
    fun `정해 둔 시간이 지나면 소리가 계속 나도 넘긴다`() = runTest {
        val phone = FakePhone(mapOf("page1" to page1), "page1").apply { playing = false }
        val started = ArrayList<Long>()
        val looping = FakePhone(mapOf("page1" to page1), "page1") { action ->
            if (action.startsWith("tap:")) {
                playing = true
                started += testScheduler.currentTime
            }
            null
        }.apply { playing = false }
        val auto = AutoPlay.create(looping, SafetyPolicy(), page1, play(page1, "Rocky"), 30, playingNow = false)!!
        val job = launch { auto.run() }
        advanceTimeBy(70_000)
        job.cancel()
        assertEquals(listOf("tap:재생 Rocky", "tap:재생 Et Je Danse", "tap:재생 WONDER"), looping.actions.take(3))
        assertTrue(started[1] - started[0] in 30_000..31_000)
        assertNotNull(phone)
    }

    @Test
    fun `말을 걸어 멈췄다가 다시 돌리면 이어서 한다`() = runTest {
        val phone = phone().apply { soundPolls = 0 }
        val auto = AutoPlay.create(phone, SafetyPolicy(), page1, play(page1, "Rocky"), 0, playingNow = false)!!
        val job = launch { auto.run() }
        advanceTimeBy(1_000) // 첫 곡이 나오는 중
        job.cancel()
        assertEquals(listOf("tap:재생 Rocky"), phone.actions)

        phone.soundPolls = 4 // 대화가 끝나고 소리가 돌아왔다
        val again = launch { auto.run() }
        advanceTimeBy(8_000)
        again.cancel()
        assertEquals(listOf("tap:재생 Rocky", "tap:재생 Et Je Danse"), phone.actions.take(2))
    }

    @Test
    fun `멈춘 곡은 처음부터 다시 누르지 않고 재생 키로 잇는다`() = runTest {
        val phone = FakePhone(mapOf("page1" to page1), "page1") { action ->
            if (action == "media:play") soundPolls = 4
            null
        }.apply { soundPolls = 0 }
        val auto = AutoPlay.create(phone, SafetyPolicy(), page1, play(page1, "Rocky"), 0, playingNow = true)!!
        val job = launch { auto.run() }
        advanceTimeBy(9_000)
        job.cancel()
        assertEquals(listOf("media:play"), phone.actions.take(1))
        assertTrue("tap:재생 Rocky" !in phone.actions)
    }

    @Test
    fun `같은 제목이 두 번 나와도 순서를 잃지 않는다`() = runTest {
        val dup = list(row(0, "오리지널 오디오", "mumu", "1"), row(1, "Raga La", "Krusty"), row(2, "오리지널 오디오", "mumu", "2"), row(3, "Sea", "Lora"))
        val phone = FakePhone(mapOf("dup" to dup), "dup") { action ->
            if (action.startsWith("tap:")) soundPolls = 4
            null
        }.apply { soundPolls = 0 }
        val auto = AutoPlay.create(phone, SafetyPolicy(), dup, dup.elements.first { it.label == "재생 1" }, 0, playingNow = false)!!
        auto.run()
        assertEquals(listOf("tap:재생 1", "tap:재생 Raga La", "tap:재생 2", "tap:재생 Sea"), phone.actions.filter { it.startsWith("tap:") })
    }

    @Test
    fun `다른 앱으로 가면 멈추고 소리가 안 나면 직접 터치해 본 뒤 포기한다`() = runTest {
        val leaving = FakePhone(mapOf("page1" to page1, "other" to other), "page1") { action ->
            if (action == "tap:재생 Rocky") {
                soundPolls = 4
                "other"
            } else {
                null
            }
        }.apply { soundPolls = 0 }
        val left = AutoPlay.create(leaving, SafetyPolicy(), page1, play(page1, "Rocky"), 0, playingNow = false)!!.run()
        assertTrue(left.contains("다른 화면"))
        assertEquals(listOf("tap:재생 Rocky"), leaving.actions)

        val mute = FakePhone(mapOf("page1" to page1), "page1").apply { soundPolls = 0 }
        val dead = AutoPlay.create(mute, SafetyPolicy(), page1, play(page1, "Rocky"), 0, playingNow = false)!!.run()
        assertTrue(dead.contains("재생이 시작되지 않아"))
        assertEquals(listOf("tap:재생 Rocky", "touch:재생 Rocky"), mute.actions.take(2))
        assertEquals(6, mute.actions.size) // 세 줄을 두 번씩 눌러 보고 그만둔다
    }

    @Test
    fun `같은 가수의 다른 곡도 한 번씩 순서대로 재생한다`() = runTest {
        val album = list(row(0, "첫 곡", "같은 가수"), row(1, "둘째 곡", "같은 가수"), row(2, "셋째 곡", "같은 가수"))
        val phone = FakePhone(mapOf("album" to album), "album") { action ->
            if (action.startsWith("tap:")) soundPolls = 4
            null
        }.apply { soundPolls = 0 }
        AutoPlay.create(phone, SafetyPolicy(), album, play(album, "첫 곡"), 0, false)!!.run()
        assertEquals(listOf("tap:재생 첫 곡", "tap:재생 둘째 곡", "tap:재생 셋째 곡"), phone.actions.filter { it.startsWith("tap:") })
    }

    @Test
    fun `재시도 전에 목록이 바뀌면 같은 위치의 다른 버튼을 누르지 않는다`() = runTest {
        val phone = FakePhone(mapOf("page1" to page1, "page2" to page2), "page1") { "page2" }
            .apply { soundPolls = 0 }
        AutoPlay.create(phone, SafetyPolicy(), page1, play(page1, "Rocky"), 0, false)!!.run()
        assertEquals(listOf("tap:재생 Rocky"), phone.actions)
    }

    @Test
    fun `차례로 누를 목록이 아니면 만들지 않는다`() {
        val phone = phone()
        assertNull(AutoPlay.create(phone, SafetyPolicy(), page1, page1.elements.first { it.label == "검색" }, 0, false))
        val bank = ScreenSnapshot.blocked("viva.republica.toss", "토스")
        assertNull(AutoPlay.create(phone, SafetyPolicy(), bank, play(page1, "Rocky"), 0, false))
    }

    @Test
    fun `Claude가 연속 재생을 맡기면 답이 끝난 뒤 돌 일로 넘어온다`() = runTest {
        val got = ArrayList<Routine>()
        val llm = FakeLlm(
            listOf(
                call(ToolDefs.AUTOPLAY, "element_id" to page1.elements.first { it.label == "검색" }.id, "seconds_each" to 0),
                call(ToolDefs.AUTOPLAY, "element_id" to play(page1, "Rocky").id, "seconds_each" to 0),
                say("연속 재생을 시작합니다."),
            ),
        )
        val phone = phone().apply { soundPolls = 0 }
        val out = AgentLoop(llm, phone, FakeUser(), SafetyPolicy(), startRoutine = { got += it; true })
            .run("저장된 오디오 순서대로 계속 틀어줘", AppIndex(TEST_APPS), "지금")
        assertEquals(Status.DONE, out.status)
        assertTrue(llm.toolResults[0].single().isError) // 목록의 버튼이 아니다
        assertFalse(llm.toolResults[1].single().isError)
        assertTrue(llm.toolResults[1].single().content.contains("Rocky"))
        assertTrue(got.single() is AutoPlay)
        assertTrue(phone.actions.isEmpty()) // 첫 곡도 뒤에서 도는 일이 누른다
        assertTrue(llm.system.contains("autoplay") && llm.tools.any { it.name == ToolDefs.AUTOPLAY })
    }
}

class AutoScrollTest {
    private val page = { n: Int -> screenOf("com.nhn.android.nbooks", "시리즈", label("환생천마 11화"), label("본문 $n")) }
    private val screens = mapOf("p1" to page(1), "p2" to page(2), "p3" to page(3), "talk" to screenOf("com.kakao.talk", "카카오톡", button("전송")))
    private val black = ScreenSnapshot("com.nhn.android.nbooks", "시리즈", emptyList())

    @Test
    fun `간격마다 넘기다가 끝에 닿으면 마친다`() = runTest {
        val phone = FakePhone(screens, "p1") { action ->
            when {
                !action.startsWith("glide:") -> null
                current == "p1" -> "p2"
                current == "p2" -> "p3"
                else -> null
            }
        }
        val scroll = AutoScroll(phone, "com.nhn.android.nbooks", Direction.DOWN, 5)
        val start = testScheduler.currentTime
        val why = scroll.run()
        assertEquals(List(5) { "glide:down:45" }, phone.actions) // 두 번 넘어가고 세 번은 그대로
        assertTrue(why.contains("끝까지"))
        assertEquals(25_000L, testScheduler.currentTime - start)
    }

    @Test
    fun `글을 읽을 수 없는 화면에서도 넘기고 다른 앱으로 가면 마친다`() = runTest {
        var moves = 0
        val phone = FakePhone(mapOf("black" to black, "talk" to screens.getValue("talk")), "black") { _ ->
            if (++moves == 4) "talk" else null
        }
        val why = AutoScroll(phone, "com.nhn.android.nbooks", Direction.DOWN, 3).run()
        assertEquals(4, phone.actions.size)
        assertTrue(why.contains("다른 화면"))
    }

    @Test
    fun `더 빠르게 더 느리게로 간격을 바꾼다`() {
        val scroll = AutoScroll(FakePhone(screens, "p1"), "x", Direction.DOWN, 6)
        scroll.pace(faster = true)
        assertEquals(4, scroll.seconds)
        scroll.pace(faster = false)
        assertEquals(7, scroll.seconds)
        repeat(20) { scroll.pace(faster = true) }
        assertEquals(1, scroll.seconds)
        repeat(20) { scroll.pace(faster = false) }
        assertEquals(60, scroll.seconds)
    }

    @Test
    fun `뒤에서 도는 일을 다루는 말을 알아듣는다`() {
        for (t in listOf("그만", "멈춰", "자동 스크롤 꺼줘", "스크롤 그만", "연속 재생 그만해", "갤럭시야 그만", "됐어", "정지")) {
            assertEquals(t, Control.STOP, Routine.control(t))
        }
        for (t in listOf("더 빠르게", "빨리", "좀 더 빨리 내려줘", "속도 올려줘")) assertEquals(t, Control.FASTER, Routine.control(t))
        for (t in listOf("더 느리게", "천천히", "좀 천천히 해줘", "너무 빨라")) assertEquals(t, Control.SLOWER, Routine.control(t))
        for (t in listOf("카톡 열어", "다음 화 눌러줘", "빨리 카톡 열어", "그만 보내", "")) assertNull(t, Routine.control(t))
    }

    @Test
    fun `자동 스크롤은 말 한마디로 바로 시작한다`() = runTest {
        val apps = AppIndex(TEST_APPS)
        val now = LocalDateTime.of(2026, 12, 8, 22, 0)
        for (t in listOf("자동 스크롤", "자동 스크롤 해줘", "자동으로 내려줘", "자동으로 아래로 스크롤해줘", "계속 내려줘", "알아서 넘겨줘", "자동 스크롤 시작")) {
            assertEquals(t, FastCommand.AutoScroll, FastCommands.parse(t, apps, now))
        }
        for (t in listOf("내려줘", "스크롤", "자동차 검색해줘", "계속해", "자동으로 재생해줘")) {
            assertFalse(t, FastCommands.parse(t, apps, now) == FastCommand.AutoScroll)
        }

        val got = ArrayList<Routine>()
        val phone = FakePhone(mapOf("black" to black), "black")
        val record = CommandRunner(phone, FakeUser(), SafetyPolicy(), { null }, startRoutine = { got += it; true }, scrollSeconds = { 8 })
            .run("자동 스크롤 해줘")
        assertEquals(Status.DONE, record.status)
        assertEquals(8, (got.single() as AutoScroll).seconds)
        assertTrue(record.spoken.contains("자동 스크롤"))
        assertTrue(phone.actions.isEmpty())
    }

    @Test
    fun `Claude도 자동 스크롤을 맡길 수 있다`() = runTest {
        val got = ArrayList<Routine>()
        val llm = FakeLlm(listOf(call(ToolDefs.AUTOSCROLL, "direction" to "down", "seconds" to 10), say("자동 스크롤을 시작합니다.")))
        AgentLoop(llm, FakePhone(mapOf("black" to black), "black"), FakeUser(), SafetyPolicy(), startRoutine = { got += it; true })
            .run("10초마다 내려줘", AppIndex(TEST_APPS), "지금")
        assertFalse(llm.toolResults.single().single().isError)
        assertEquals(10, (got.single() as AutoScroll).seconds)
    }
}
