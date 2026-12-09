package com.mslee.galaxyvoice

import com.mslee.galaxyvoice.FakeLlm.Companion.call
import com.mslee.galaxyvoice.FakeLlm.Companion.say
import com.mslee.galaxyvoice.core.action.AppIndex
import com.mslee.galaxyvoice.core.agent.AgentConfig
import com.mslee.galaxyvoice.core.agent.AgentLoop
import com.mslee.galaxyvoice.core.agent.CommandRecord
import com.mslee.galaxyvoice.core.agent.CommandRunner
import com.mslee.galaxyvoice.core.agent.Exchange
import com.mslee.galaxyvoice.core.agent.LlmClient
import com.mslee.galaxyvoice.core.agent.LlmException
import com.mslee.galaxyvoice.core.agent.LlmSession
import com.mslee.galaxyvoice.core.agent.LlmTurn
import com.mslee.galaxyvoice.core.agent.Status
import com.mslee.galaxyvoice.core.agent.StopKind
import com.mslee.galaxyvoice.core.agent.ToolCall
import com.mslee.galaxyvoice.core.agent.ToolDefs
import com.mslee.galaxyvoice.core.agent.ToolResult
import com.mslee.galaxyvoice.core.agent.ToolSpec
import com.mslee.galaxyvoice.core.agent.Usage
import com.mslee.galaxyvoice.core.agent.UserChannel
import com.mslee.galaxyvoice.core.safety.ConfirmRequest
import com.mslee.galaxyvoice.core.safety.SafetyPolicy
import com.mslee.galaxyvoice.core.screen.ScreenSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class AgentLoopTest {
    private val home = screenOf("com.sec.android.app.launcher", "One UI 홈", icon(desc = "카카오톡"), icon(desc = "YouTube"))
    private val chatList = screenOf(
        "com.kakao.talk", "카카오톡",
        icon(desc = "검색"),
        group(label("김과장"), label("내일 봐요"), clickable = true),
        group(label("박대리"), label("넵"), clickable = true),
    )
    private val chatRoom = screenOf(
        "com.kakao.talk", "카카오톡",
        label("김과장"),
        input(hint = "메시지 입력", id = "com.kakao.talk:id/message_edit_text"),
        button(desc = "전송"),
    )
    private val sent = screenOf(
        "com.kakao.talk", "카카오톡",
        label("김과장"), label("10분 늦습니다"),
        input(hint = "메시지 입력", id = "com.kakao.talk:id/message_edit_text"),
    )
    private val bank = screenOf("viva.republica.toss", "토스", label("잔액 1,234,567원"), button("송금"))
    private val login = screenOf("com.example.shop", "쇼핑", input(hint = "아이디"), password(), button("로그인"))
    private val search = screenOf(
        "com.google.android.youtube", "YouTube",
        input(hint = "YouTube 검색", id = "com.google.android.youtube:id/search_edit_text"),
    )

    private val screens = mapOf(
        "home" to home, "chatList" to chatList, "chatRoom" to chatRoom, "sent" to sent,
        "bank" to bank, "login" to login, "search" to search,
    )

    private fun phone(start: String = "home") = FakePhone(screens, start, TEST_APPS) { action ->
        when {
            action == "open:com.kakao.talk" -> "chatList"
            action.startsWith("tap:김과장") -> "chatRoom"
            action == "tap:전송" -> "sent"
            action == "press:home" -> "home"
            else -> null
        }
    }

    private fun id(screen: ScreenSnapshot, labelPart: String) = screen.elements.first { it.label.contains(labelPart) }.id

    private suspend fun run(
        llm: FakeLlm,
        phone: FakePhone,
        user: FakeUser = FakeUser(),
        config: AgentConfig = AgentConfig(),
        command: String = "카톡으로 김과장한테 10분 늦는다고 보내줘",
    ) = AgentLoop(llm, phone, user, SafetyPolicy(), config).run(command, AppIndex(TEST_APPS), "2026년 12월 8일 화요일 오후 2시 0분")

    private val sendScript = listOf(
        call(ToolDefs.OPEN_APP, "app_name" to "카카오톡"),
        call(ToolDefs.TAP, "element_id" to id(chatList, "김과장"), "purpose" to "김과장 대화방 열기"),
        call(ToolDefs.TYPE_TEXT, "element_id" to id(chatRoom, "메시지 입력"), "text" to "10분 늦습니다"),
        call(ToolDefs.TAP, "element_id" to id(chatRoom, "전송"), "purpose" to "김과장에게 '10분 늦습니다' 메시지 전송"),
        say("김과장님께 10분 늦는다고 보냈습니다."),
    )

    @Test
    fun `메시지 보내기는 화면을 따라가다 전송 직전에 확인받는다`() = runTest {
        val llm = FakeLlm(sendScript)
        val phone = phone()
        val user = FakeUser(confirmAnswer = true)
        val out = run(llm, phone, user)

        assertEquals(Status.DONE, out.status)
        assertEquals("김과장님께 10분 늦는다고 보냈습니다.", out.spoken)
        assertEquals(4, out.steps)
        assertEquals(
            listOf("open:com.kakao.talk", "tap:김과장 · 내일 봐요", "type:메시지 입력=10분 늦습니다", "tap:전송"),
            phone.actions,
        )
        // 확인 질문은 전송 한 번뿐이고, 입력한 내용이 담겨 있다.
        assertEquals(1, user.confirms.size)
        assertEquals("김과장에게 '10분 늦습니다' 메시지 전송. 진행할까요?", user.confirms[0].spoken)
        assertTrue(user.confirms[0].detail.contains("10분 늦습니다"))
        // 첫 메시지에는 명령·시각·앱 목록·화면이 들어가고, 고정 지시문에는 들어가지 않는다.
        val first = llm.userMessages.single()
        assertTrue(first.contains("[명령]\n카톡으로 김과장한테 10분 늦는다고 보내줘"))
        assertTrue(first.contains("카카오톡, "))
        assertTrue(first.contains("One UI 홈"))
        assertFalse(llm.system.contains("2026"))
        assertEquals(ToolDefs.ALL, llm.tools)
        // 도구 결과마다 새 화면이 붙는다.
        assertTrue(llm.toolResults[0].single().content.contains("[현재 화면]\n앱: 카카오톡"))
        assertTrue(llm.toolResults[3].single().content.contains("10분 늦습니다"))
        assertEquals(Usage(500, 50, 0, 0), out.usage)
        assertEquals(4, out.trace.size)
    }

    @Test
    fun `사용자가 거절하면 누르지 않고 거절했다고 알린다`() = runTest {
        val llm = FakeLlm(sendScript.dropLast(1) + say("보내지 않았습니다."))
        val phone = phone()
        val out = run(llm, phone, FakeUser(confirmAnswer = false))

        assertEquals(Status.DONE, out.status)
        assertFalse(phone.actions.contains("tap:전송"))
        val result = llm.toolResults.last().single()
        assertTrue(result.content.contains("사용자가 거절"))
        assertFalse(result.isError)
        // 누르지 않았으니 '눌렀는데 화면이 그대로'라는 안내는 붙지 않는다.
        assertFalse(result.content.contains("달라진 것이 없습니다"))
    }

    /** 확인 질문에 "예"라고 답하되, 답하는 사이에 폰 화면을 [during]으로 바꿔 놓는 사용자. */
    private fun approvingWhile(phone: FakePhone, during: String) = object : UserChannel {
        override fun status(text: String) = Unit
        override suspend fun ask(question: String): String? = null
        override suspend fun confirm(request: ConfirmRequest): Boolean {
            phone.current = during
            return true
        }
    }

    @Test
    fun `승인을 기다리는 동안 그 버튼이 사라졌으면 승인받았어도 누르지 않는다`() = runTest {
        val llm = FakeLlm(sendScript.dropLast(1) + say("화면이 바뀌어 보내지 못했습니다."))
        val phone = phone()
        // 답하는 사이에 대화방이 닫히고 대화 목록이 앞에 온 상황.
        val out = AgentLoop(llm, phone, approvingWhile(phone, "chatList"), SafetyPolicy())
            .run("카톡으로 김과장한테 10분 늦는다고 보내줘", AppIndex(TEST_APPS), "지금")

        assertEquals(Status.DONE, out.status)
        assertFalse(phone.actions.any { it.startsWith("tap:전송") })
        assertEquals(3, phone.actions.size) // 열기, 대화방 들어가기, 입력까지만
        val result = llm.toolResults.last().single()
        assertTrue(result.isError)
        assertTrue(result.content.contains("화면이 바뀌어 누르지 않았습니다"))
        // 새 화면을 함께 보여 줘서 Claude가 다시 판단할 수 있게 한다.
        assertTrue(result.content.contains("박대리"))
    }

    @Test
    fun `승인을 기다리는 동안 다른 앱이 앞에 왔으면 누르지 않는다`() = runTest {
        val llm = FakeLlm(sendScript.dropLast(1) + say("보내지 못했습니다."))
        val phone = phone()
        val out = AgentLoop(llm, phone, approvingWhile(phone, "home"), SafetyPolicy())
            .run("카톡으로 김과장한테 10분 늦는다고 보내줘", AppIndex(TEST_APPS), "지금")

        assertEquals(Status.DONE, out.status)
        assertFalse(phone.actions.any { it.startsWith("tap:전송") })
        assertTrue(llm.toolResults.last().single().isError)
    }

    @Test
    fun `승인을 기다리는 동안 번호만 밀렸으면 같은 버튼을 찾아 누른다`() = runTest {
        // 새 메시지가 와서 화면 요소의 번호가 하나씩 밀린 대화방.
        val shifted = screenOf(
            "com.kakao.talk", "카카오톡",
            label("김과장"), label("어디쯤이세요?"),
            input(hint = "메시지 입력", id = "com.kakao.talk:id/message_edit_text"),
            button(desc = "전송"),
        )
        assertTrue(id(shifted, "전송") != id(chatRoom, "전송"))
        val llm = FakeLlm(sendScript)
        val phone = FakePhone(screens + ("shifted" to shifted), "home", TEST_APPS) { action ->
            when {
                action == "open:com.kakao.talk" -> "chatList"
                action.startsWith("tap:김과장") -> "chatRoom"
                action == "tap:전송" -> "sent"
                else -> null
            }
        }
        val out = AgentLoop(llm, phone, approvingWhile(phone, "shifted"), SafetyPolicy())
            .run("카톡으로 김과장한테 10분 늦는다고 보내줘", AppIndex(TEST_APPS), "지금")

        assertEquals(Status.DONE, out.status)
        assertEquals("tap:전송", phone.actions.last())
        assertFalse(llm.toolResults.last().single().isError)
    }

    @Test
    fun `눌러도 화면이 그대로면 그 사실을 알려 준다`() = runTest {
        val llm = FakeLlm(
            listOf(
                call(ToolDefs.OPEN_APP, "app_name" to "카카오톡"),
                call(ToolDefs.TAP, "element_id" to id(chatList, "검색"), "purpose" to "검색 열기"), // 가짜 폰에서 아무 일도 안 일어나는 버튼
                call(ToolDefs.SCROLL, "direction" to "down", "element_id" to 0),
                call(ToolDefs.TAP, "element_id" to id(chatList, "김과장"), "purpose" to "대화방 열기"),
                say("대화방을 열었습니다."),
            ),
        )
        val out = run(llm, phone())

        assertEquals(Status.DONE, out.status)
        val opened = llm.toolResults[0].single()
        val deadTap = llm.toolResults[1].single()
        val deadScroll = llm.toolResults[2].single()
        val goodTap = llm.toolResults[3].single()
        assertFalse(opened.content.contains("달라진 것이 없습니다"))
        assertTrue(deadTap.content.contains("글로 된 화면에는 달라진 것이 없습니다"))
        assertFalse(deadTap.isError) // 실패가 아니라 참고 정보다
        assertTrue(deadScroll.content.contains("글로 된 화면에는 달라진 것이 없습니다"))
        assertFalse(goodTap.content.contains("달라진 것이 없습니다"))
        // 기록에도 같은 안내가 남아, 공유받았을 때 헛눌림을 알아볼 수 있다.
        assertTrue(out.trace[1].result.contains("달라진 것이 없습니다"))
    }

    @Test
    fun `차단 앱이 앞에 있으면 화면을 보내지 않고 조작도 막는다`() = runTest {
        val llm = FakeLlm(
            listOf(
                call(ToolDefs.TAP, "element_id" to 2, "purpose" to "송금"),
                call(ToolDefs.PRESS, "key" to "back"),
                say("이 앱은 안전을 위해 조작하지 않습니다."),
            ),
        )
        val phone = phone("bank")
        val out = run(llm, phone, command = "잔액 알려줘")

        assertEquals(Status.DONE, out.status)
        assertTrue(phone.actions.isEmpty())
        assertFalse(llm.userMessages.single().contains("1,234,567"))
        assertTrue(llm.userMessages.single().contains("화면을 읽지 않습니다"))
        assertTrue(llm.toolResults.all { it.single().isError })
    }

    @Test
    fun `차단 앱에서도 다른 앱 열기와 홈은 된다`() = runTest {
        val llm = FakeLlm(listOf(call(ToolDefs.PRESS, "key" to "home"), call(ToolDefs.OPEN_APP, "app_name" to "카톡"), say("열었습니다.")))
        val phone = phone("bank")
        run(llm, phone)
        assertEquals(listOf("press:home", "open:com.kakao.talk"), phone.actions)
    }

    @Test
    fun `비밀번호 칸에는 입력하지 않는다`() = runTest {
        val llm = FakeLlm(
            listOf(
                call(ToolDefs.TYPE_TEXT, "element_id" to 2, "text" to "1234"),
                say("비밀번호는 직접 입력해 주세요."),
            ),
        )
        val phone = phone("login")
        run(llm, phone)
        assertTrue(phone.actions.isEmpty())
        assertTrue(llm.toolResults[0].single().isError)
        assertFalse(llm.userMessages.single().contains("hunter2"))
    }

    @Test
    fun `검색창의 엔터는 그냥 누르고 메시지 칸의 엔터는 확인받는다`() = runTest {
        val searchUser = FakeUser()
        val searchPhone = phone("search")
        run(
            FakeLlm(listOf(call(ToolDefs.TYPE_TEXT, "element_id" to 1, "text" to "아이유"), call(ToolDefs.PRESS, "key" to "enter"), say("검색했습니다."))),
            searchPhone, searchUser,
        )
        assertTrue(searchUser.confirms.isEmpty())
        assertEquals("press:enter", searchPhone.actions.last())

        val chatUser = FakeUser(confirmAnswer = false)
        val chatPhone = phone("chatRoom")
        run(
            FakeLlm(listOf(call(ToolDefs.TYPE_TEXT, "element_id" to 2, "text" to "안녕하세요"), call(ToolDefs.PRESS, "key" to "enter"), say("보내지 않았습니다."))),
            chatPhone, chatUser,
        )
        assertEquals(1, chatUser.confirms.size)
        assertFalse(chatPhone.actions.contains("press:enter"))
    }

    @Test
    fun `없는 번호나 잘못된 값은 오류로 돌려주고 계속 틀리면 멈춘다`() = runTest {
        val bad = (1..10).map { call(ToolDefs.TAP, "element_id" to 99, "purpose" to "x") }
        val llm = FakeLlm(bad)
        val phone = phone()
        val out = run(llm, phone, config = AgentConfig(maxErrorsInRow = 3))
        assertEquals(Status.ERROR, out.status)
        assertEquals(3, out.steps)
        assertTrue(phone.actions.isEmpty())
        assertTrue(llm.toolResults[0].single().content.contains("[99]"))
    }

    @Test
    fun `단계 한도를 넘으면 멈춘다`() = runTest {
        val llm = FakeLlm((1..10).map { call(ToolDefs.WAIT, "seconds" to 1) })
        val out = run(llm, phone(), config = AgentConfig(maxSteps = 3))
        assertEquals(Status.STEP_LIMIT, out.status)
        assertEquals(3, out.steps)
    }

    @Test
    fun `시간 한도를 넘으면 멈춘다`() = runTest {
        var clock = 0L
        val llm = FakeLlm((1..10).map { call(ToolDefs.SCROLL, "direction" to "down", "element_id" to 0) })
        val loop = AgentLoop(llm, phone(), FakeUser(), SafetyPolicy(), AgentConfig(maxMillis = 1000), nowMillis = { clock.also { clock += 600 } })
        val out = loop.run("아래로 계속 내려줘", AppIndex(TEST_APPS), "지금")
        assertEquals(Status.TIME_LIMIT, out.status)
    }

    @Test
    fun `Claude가 거절하면 안내하고 끝낸다`() = runTest {
        val out = run(FakeLlm(listOf(say("", StopKind.REFUSAL))), phone())
        assertEquals(Status.REFUSED, out.status)
        assertTrue(out.spoken.isNotBlank())
    }

    @Test
    fun `한 번에 여러 동작을 요청해도 첫 동작만 실행한다`() = runTest {
        val two = LlmTurn(
            "",
            listOf(
                ToolCall("a", ToolDefs.OPEN_APP, mapOf("app_name" to "카카오톡")),
                ToolCall("b", ToolDefs.TAP, mapOf("element_id" to 1, "purpose" to "x")),
            ),
            StopKind.TOOL_USE,
        )
        val llm = FakeLlm(listOf(two, say("끝")))
        val phone = phone()
        run(llm, phone)
        assertEquals(listOf("open:com.kakao.talk"), phone.actions)
        val results = llm.toolResults.single()
        assertEquals(listOf("a", "b"), results.map { it.callId })
        assertFalse(results[0].isError)
        assertTrue(results[1].isError)
    }

    @Test
    fun `되묻기의 답을 Claude에게 전한다`() = runTest {
        val llm = FakeLlm(listOf(call(ToolDefs.ASK_USER, "question" to "어느 김과장님인가요?"), say("알겠습니다.")))
        val user = FakeUser(askAnswer = "영업팀")
        run(llm, phone(), user)
        assertEquals(listOf("어느 김과장님인가요?"), user.questions)
        assertTrue(llm.toolResults[0].single().content.contains("사용자의 답: \"영업팀\""))
    }

    @Test
    fun `동작이 실패하면 실패했다고 알린다`() = runTest {
        val llm = FakeLlm(listOf(call(ToolDefs.TAP, "element_id" to 1, "purpose" to "카카오톡 열기"), say("안 됩니다.")))
        val phone = phone().apply { failNext = true }
        run(llm, phone)
        val r = llm.toolResults[0].single()
        assertTrue(r.isError)
        assertTrue(r.content.contains("누르지 못했습니다"))
    }
}

class CommandRunnerTest {
    private val home = screenOf("com.sec.android.app.launcher", "One UI 홈", icon(desc = "카카오톡"))
    private val now = LocalDateTime.of(2026, 12, 8, 14, 0)

    private fun phone() = FakePhone(mapOf("home" to home), "home", TEST_APPS)

    private fun runner(
        phone: FakePhone,
        llm: () -> LlmClient?,
        user: UserChannel = FakeUser(),
        records: MutableList<CommandRecord> = ArrayList(),
    ) = CommandRunner(phone, user, SafetyPolicy(), llm, now = { now }, onRecord = { records += it })

    private val noLlm: () -> LlmClient? = { error("빠른 명령은 Claude를 부르면 안 된다") }

    @Test
    fun `빠른 명령은 Claude 없이 바로 실행한다`() = runTest {
        val phone = phone()
        val records = ArrayList<CommandRecord>()
        val r = runner(phone, noLlm, records = records)

        assertEquals("", r.run("카톡 열어줘").spoken) // 시킨 일이 잘 되면 말하지 않는다
        assertEquals("", r.run("뒤로").spoken)
        assertEquals("", r.run("볼륨 올려줘").spoken)
        assertEquals("", r.run("손전등 켜줘").spoken)
        assertEquals("오후 7시 알람.", r.run("7시 알람 맞춰줘").spoken) // 시각은 짧게 알려 준다
        assertEquals("내일 오전 7시 30분 알람.", r.run("내일 아침 7시 반에 깨워줘").spoken)
        assertEquals("5분 타이머.", r.run("갤럭시야, 5분 타이머 맞춰줘").spoken)
        assertEquals(
            listOf("open:com.kakao.talk", "press:back", "volume:UP", "flash:true", "alarm:19:0", "alarm:7:30", "timer:300"),
            phone.actions,
        )
        assertEquals(7, records.size)
        assertTrue(records.all { it.kind == CommandRecord.Kind.FAST && it.status == Status.DONE })
    }

    @Test
    fun `시킨 일은 말없이 끝내고 질문에는 답한다`() = runTest {
        // Claude가 (완료)라고만 답하면 말하지 않는다.
        val done = runner(phone(), { FakeLlm(listOf(say("(완료)"))) }).run("유튜브에서 아이유 틀어줘")
        assertEquals(Status.DONE, done.status)
        assertEquals("", done.spoken)
        // 꼭 알릴 것을 덧붙였으면 그것만 읽는다.
        val note = runner(phone(), { FakeLlm(listOf(say("(완료) 김과장이 두 명이라 김민수 과장에게 보냈습니다."))) })
            .run("김과장한테 보내줘")
        assertEquals("김과장이 두 명이라 김민수 과장에게 보냈습니다.", note.spoken)
        // 질문에 대한 답은 그대로 읽는다.
        val answer = runner(phone(), { FakeLlm(listOf(say("지금 화면은 카카오톡 채팅 목록입니다."))) }).run("지금 화면 뭐야")
        assertEquals("지금 화면은 카카오톡 채팅 목록입니다.", answer.spoken)
    }

    @Test
    fun `빠른 명령이 실패하면 실패했다고 말한다`() = runTest {
        val phone = phone().apply { failNext = true }
        val record = runner(phone, noLlm).run("카톡 열어줘")
        assertEquals(Status.ERROR, record.status)
        assertEquals("카카오톡 앱을 열지 못했습니다.", record.spoken)
    }

    @Test
    fun `API 키가 없으면 키를 넣으라고 안내한다`() = runTest {
        val record = runner(phone(), { null }).run("카톡으로 김과장한테 늦는다고 보내줘")
        assertEquals(Status.ERROR, record.status)
        assertTrue(record.spoken.contains("API 키"))
    }

    @Test
    fun `이어지는 대화에서는 앞서 주고받은 말을 Claude에게 함께 알려 준다`() = runTest {
        val llm = FakeLlm(listOf(say("김과장님 대화방을 열었습니다."), say("입력했습니다.")))
        val r = runner(phone(), { llm })
        val first = r.run("카톡에서 김과장 대화방 열어줘")
        assertFalse(llm.userMessages[0].contains("[이전 대화]"))

        r.run("거기에 10분 늦는다고 써줘", listOf(Exchange(first.command, first.spoken), Exchange("뒤로", "")))
        val second = llm.userMessages[1]
        assertTrue(second.startsWith("[이전 대화]\n사용자: 카톡에서 김과장 대화방 열어줘\n갤럭시: 김과장님 대화방을 열었습니다.\n"))
        assertTrue(second.contains("사용자: 뒤로\n갤럭시: (바로 실행함)\n"))
        assertTrue(second.contains("[명령]\n거기에 10분 늦는다고 써줘"))
        assertTrue(second.indexOf("[이전 대화]") < second.indexOf("[명령]"))
    }

    @Test
    fun `그 밖의 명령은 Claude에게 맡기고 기록을 남긴다`() = runTest {
        val llm = FakeLlm(listOf(call(ToolDefs.OPEN_APP, "app_name" to "카카오톡"), say("열어 두었습니다.")))
        val records = ArrayList<CommandRecord>()
        val record = runner(phone(), { llm }, records = records).run("카톡에서 안 읽은 메시지 있는지 봐줘")
        assertEquals(CommandRecord.Kind.AGENT, record.kind)
        assertEquals("열어 두었습니다.", record.spoken)
        assertEquals(1, record.steps)
        assertEquals(Usage(200, 20, 0, 0), record.usage)
        assertEquals(listOf(record), records)
        assertTrue(llm.userMessages.single().contains("2026년 12월 8일 화요일 오후 2시 0분"))
    }

    @Test
    fun `Claude 오류는 종류에 맞게 안내한다`() = runTest {
        fun failing(kind: LlmException.Kind) = object : LlmClient {
            override fun newSession(system: String, tools: List<ToolSpec>) = object : LlmSession {
                override suspend fun start(userText: String): LlmTurn = throw LlmException(kind, "boom")
                override suspend fun submitToolResults(results: List<ToolResult>): LlmTurn = throw LlmException(kind, "boom")
            }
        }
        val auth = runner(phone(), { failing(LlmException.Kind.AUTH) }).run("오늘 일정 정리해줘")
        assertEquals(Status.ERROR, auth.status)
        assertTrue(auth.spoken.contains("API 키"))
        assertTrue(auth.error!!.contains("AUTH"))
        val net = runner(phone(), { failing(LlmException.Kind.NETWORK) }).run("오늘 일정 정리해줘")
        assertTrue(net.spoken.contains("인터넷"))
    }

    @Test
    fun `도중에 중지하면 취소로 기록한다`() = runTest {
        val llm = FakeLlm(listOf(call(ToolDefs.OPEN_APP, "app_name" to "카카오톡"), call(ToolDefs.ASK_USER, "question" to "누구에게 보낼까요?"), say("끝")))
        val waiting = object : UserChannel {
            override fun status(text: String) = Unit
            override suspend fun confirm(request: ConfirmRequest): Boolean = awaitCancellation()
            override suspend fun ask(question: String): String? = awaitCancellation()
        }
        val records = ArrayList<CommandRecord>()
        val phone = phone()
        val job = launch {
            try {
                runner(phone, { llm }, waiting, records).run("카톡 보내줘 아무나")
            } catch (e: CancellationException) {
                throw e
            }
        }
        testScheduler.advanceUntilIdle()
        job.cancelAndJoin()
        assertEquals(Status.CANCELLED, records.single().status)
        assertEquals(listOf("open:com.kakao.talk"), phone.actions)
        assertEquals(2, records.single().steps)
    }

    @Test
    fun `호칭만 부르면 말씀하시라고 답한다`() = runTest {
        val record = runner(phone(), noLlm).run("갤럭시야")
        assertEquals("네, 말씀하세요.", record.spoken)
    }
}
