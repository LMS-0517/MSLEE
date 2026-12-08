package com.mslee.galaxyvoice

import com.mslee.galaxyvoice.FakeLlm.Companion.say
import com.mslee.galaxyvoice.core.action.AppIndex
import com.mslee.galaxyvoice.core.agent.CommandRecord
import com.mslee.galaxyvoice.core.agent.CommandRunner
import com.mslee.galaxyvoice.core.agent.FastCommand
import com.mslee.galaxyvoice.core.agent.FastCommands
import com.mslee.galaxyvoice.core.agent.LlmClient
import com.mslee.galaxyvoice.core.agent.Status
import com.mslee.galaxyvoice.core.agent.UserChannel
import com.mslee.galaxyvoice.core.safety.Category
import com.mslee.galaxyvoice.core.safety.ConfirmRequest
import com.mslee.galaxyvoice.core.safety.SafetyPolicy
import com.mslee.galaxyvoice.core.safety.YesNo
import com.mslee.galaxyvoice.core.voice.Echo
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

/** 말 끊고 대답하기의 메아리 거르기. */
class EchoTest {
    private val question = "카카오톡 부산권역 단톡방에서 '울산지점 재고증감 업체 작성 완료했는지 확인 부탁드립니다' 내용으로 전송 버튼을 누를까요?"

    @Test
    fun `읽고 있는 문장의 일부만 들렸으면 메아리로 버린다`() {
        assertEquals("", Echo.residue("부산권역 단톡방에서", question))
        assertEquals("", Echo.residue("전송 버튼을 누를까요", question))
        assertEquals("", Echo.residue("확인 부탁드립니다", question)) // 승인처럼 들리는 메아리도 버린다
        assertEquals("", Echo.residue("  ", question))
    }

    @Test
    fun `메아리 뒤에 붙은 사용자의 답은 살린다`() {
        assertEquals("실행", Echo.residue("누를까요 실행", "전송 버튼을 누를까요?"))
        assertEquals("응 보내", Echo.residue("버튼을 누를까요 응 보내", "전송 버튼을 누를까요?"))
        assertEquals(true, YesNo.parse(Echo.residue("누를까요 실행", "전송 버튼을 누를까요?")))
    }

    @Test
    fun `사용자가 따로 한 말은 그대로 둔다`() {
        assertEquals("실행", Echo.residue("실행", question))
        assertEquals("취소", Echo.residue("취소", question))
        assertEquals("응", Echo.residue("응", question))
    }

    @Test
    fun `거절의 말은 메아리 문장에 들어 있어도 떼어 내지 않는다`() {
        val spoken = "아직 확인 안 된 내용입니다. 보낼까요?"
        // "아직"은 읽은 문장에 있지만 망설임의 말이라 남겨 두고, 결과는 거절이다.
        assertEquals(false, YesNo.parse(Echo.residue("아직 보내지 마", spoken)))
        assertEquals(false, YesNo.parse(Echo.residue("안 보내", "안내 문구를 보낼까요?")))
    }

    @Test
    fun `명령은 앞 낱말 하나가 우연히 겹친 것으로는 떼지 않는다`() {
        val spoken = "카카오톡 열었습니다."
        assertEquals("카카오톡 다시 열어", Echo.residue("카카오톡 다시 열어", spoken, minStripWords = 2))
        assertEquals("유튜브 열어줘", Echo.residue("카카오톡 열었습니다 유튜브 열어줘", spoken, minStripWords = 2))
        assertEquals("", Echo.residue("카카오톡 열었습니다", spoken, minStripWords = 2))
    }

    @Test
    fun `확인 버튼 글자로 답해도 알아듣는다`() {
        assertEquals(true, YesNo.parse("실행"))
        assertEquals(true, YesNo.parse("실행해 줘"))
        assertEquals(true, YesNo.parse("보내기"))
        assertEquals(true, YesNo.parse("전송"))
        assertEquals(false, YesNo.parse("취소"))
        assertEquals(false, YesNo.parse("취소해"))
    }
}

/** "전송 눌러"처럼 화면의 버튼을 말로 누르기. */
class TapLabelTest {
    private val apps = AppIndex(TEST_APPS)
    private val now = LocalDateTime.of(2026, 12, 8, 14, 0)

    private fun parse(text: String) = FastCommands.parse(text, apps, now)

    @Test
    fun `버튼 이름을 말하면 누르기 명령으로 알아듣는다`() {
        assertEquals(FastCommand.TapLabel("전송"), parse("전송 눌러"))
        assertEquals(FastCommand.TapLabel("전송"), parse("전송 버튼 눌러줘"))
        assertEquals(FastCommand.TapLabel("전송"), parse("전송을 눌러 줘"))
        assertEquals(FastCommand.TapLabel("검색"), parse("검색 버튼"))
        assertEquals(FastCommand.TapLabel("좋아요"), parse("좋아요 클릭해"))
        assertEquals(FastCommand.TapLabel("확인"), parse("확인 좀 눌러주세요"))
    }

    @Test
    fun `다른 빠른 명령이 먼저고 애매한 말은 Claude에게 맡긴다`() {
        assertTrue(parse("뒤로 눌러") is FastCommand.Press)
        assertTrue(parse("카톡 열어") is FastCommand.OpenApp)
        assertNull(parse("그거 눌러"))
        assertNull(parse("이것 좀 눌러줘"))
        assertNull(parse("김과장 대화방 들어가서 맨 아래 사진 눌러"))
        assertNull(parse("전송"))
    }

    private val chatRoom = screenOf(
        "com.kakao.talk", "카카오톡",
        icon(desc = "검색"),
        label("부산권역"),
        group(label("이민승"), label("재고증감 업체"), clickable = true),
        input(hint = "메시지 입력", text = "확인 부탁드립니다", id = "com.kakao.talk:id/message_edit_text"),
        button(desc = "전송"),
        button("이모티콘"),
        button("사진 보내기"),
        button("사진 편집"),
    )
    private val bank = screenOf("viva.republica.toss", "토스", button("송금"))

    private fun phone(start: String = "chat") =
        FakePhone(mapOf("chat" to chatRoom, "bank" to bank, "other" to screenOf("com.example", "기타", button("다음"))), start, TEST_APPS)

    private val noLlm: () -> LlmClient? = { error("버튼을 찾았으면 Claude를 부르면 안 된다") }

    private fun runner(phone: FakePhone, user: UserChannel = FakeUser(), llm: () -> LlmClient? = noLlm) =
        CommandRunner(phone, user, SafetyPolicy(), llm, now = { now })

    @Test
    fun `화면에 하나뿐인 버튼은 Claude 없이 바로 누른다`() = runTest {
        val phone = phone()
        val record = runner(phone).run("이모티콘 눌러")
        assertEquals(listOf("tap:이모티콘"), phone.actions)
        assertEquals(Status.DONE, record.status)
        assertEquals(CommandRecord.Kind.FAST, record.kind)
    }

    @Test
    fun `글자 일부로도 하나뿐이면 누른다`() = runTest {
        val phone = phone()
        runner(phone).run("이민승 눌러")
        assertEquals(listOf("tap:이민승 · 재고증감 업체"), phone.actions)
    }

    @Test
    fun `보내기 같은 민감한 버튼은 확인받고 누른다`() = runTest {
        val phone = phone()
        val user = FakeUser(confirmAnswer = true)
        runner(phone, user).run("전송 눌러")
        assertEquals(Category.SEND, user.confirms.single().category)
        assertTrue(user.confirms.single().spoken.contains("확인 부탁드립니다")) // 보낼 내용을 읽어 준다
        assertEquals(listOf("tap:전송"), phone.actions)
    }

    @Test
    fun `확인을 거절하면 누르지 않는다`() = runTest {
        val phone = phone()
        val record = runner(phone, FakeUser(confirmAnswer = false)).run("전송 버튼")
        assertTrue(phone.actions.isEmpty())
        assertEquals("누르지 않았습니다.", record.spoken)
    }

    @Test
    fun `승인을 기다리는 동안 다른 앱이 앞에 왔으면 누르지 않는다`() = runTest {
        val phone = phone()
        val user = object : UserChannel {
            override fun status(text: String) = Unit
            override suspend fun ask(question: String): String? = null
            override suspend fun confirm(request: ConfirmRequest): Boolean {
                phone.current = "other"
                return true
            }
        }
        val record = runner(phone, user).run("전송 눌러")
        assertTrue(phone.actions.isEmpty())
        assertTrue(record.spoken.contains("화면이 바뀌어"))
    }

    @Test
    fun `차단 앱에서는 누르지 않는다`() = runTest {
        val phone = phone("bank")
        val record = runner(phone).run("송금 눌러")
        assertTrue(phone.actions.isEmpty())
        assertEquals(Status.ERROR, record.status)
    }

    @Test
    fun `여럿이거나 없으면 Claude에게 넘긴다`() = runTest {
        for (command in listOf("사진 눌러", "다음 눌러")) {
            val llm = FakeLlm(listOf(say("어느 것인지 알려 주세요.")))
            val phone = phone()
            val record = runner(phone, llm = { llm }).run(command)
            assertTrue(phone.actions.isEmpty())
            assertEquals(CommandRecord.Kind.AGENT, record.kind)
            assertFalse(llm.userMessages.isEmpty())
        }
    }

    @Test
    fun `입력칸과 비밀번호 칸은 말로 누르는 대상이 아니다`() {
        assertNull(chatRoom.findByLabel("메시지 입력"))
        val login = screenOf("com.example.shop", "쇼핑", password(), button("로그인"))
        assertNull(login.findByLabel("비밀번호"))
        assertEquals("로그인", login.findByLabel("로그인")?.label)
    }
}
