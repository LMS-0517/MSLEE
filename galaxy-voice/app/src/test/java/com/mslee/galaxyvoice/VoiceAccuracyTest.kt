package com.mslee.galaxyvoice

import com.mslee.galaxyvoice.core.action.AppEntry
import com.mslee.galaxyvoice.core.action.AppIndex
import com.mslee.galaxyvoice.core.action.AppMatch
import com.mslee.galaxyvoice.core.agent.CommandPicker
import com.mslee.galaxyvoice.core.agent.CommandRunner
import com.mslee.galaxyvoice.core.agent.Status
import com.mslee.galaxyvoice.core.agent.SystemPrompt
import com.mslee.galaxyvoice.core.safety.SafetyPolicy
import com.mslee.galaxyvoice.core.voice.Corrections
import com.mslee.galaxyvoice.core.voice.Hangul
import com.mslee.galaxyvoice.core.voice.Utterance
import com.mslee.galaxyvoice.core.voice.Utterance.Ending
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

/** 소리가 비슷한 이름 맞추기. */
class HangulTest {
    @Test
    fun `자모로 풀어 비교한다`() {
        assertEquals("ㄱㅏㅌㅗㄱ", Hangul.jamo("가톡"))
        assertEquals("ㅋㅏㅌㅗㄱ", Hangul.jamo("카 톡!"))
        assertEquals(1, Hangul.distance(Hangul.jamo("가톡"), Hangul.jamo("카톡")))
        assertEquals(1, Hangul.distance(Hangul.jamo("이민성"), Hangul.jamo("이민승")))
        assertEquals(1, Hangul.substringDistance(Hangul.jamo("이민성"), Hangul.jamo("이민승 · 재고증감 업체")))
    }

    @Test
    fun `가장 가까운 것이 하나로 분명할 때만 고른다`() {
        val names = listOf("카카오톡", "카카오맵", "카톡")
        assertEquals("카톡", Hangul.closest("가톡", names) { listOf(it) })
        assertEquals("카카오톡", Hangul.closest("카카오택", names) { listOf(it) })
        // 둘 다 똑같이 가까우면 고르지 않는다
        assertNull(Hangul.closest("카카오", listOf("카카오톡", "카카오맵")) { listOf(it) })
        // 한 글자는 맞추지 않는다
        assertNull(Hangul.closest("톡", names) { listOf(it) })
        // 너무 다르면 고르지 않는다
        assertNull(Hangul.closest("유튜브", names) { listOf(it) })
    }
}

class FuzzyNameTest {
    private val apps = AppIndex(TEST_APPS)

    private fun found(query: String) = (apps.find(query, strict = true) as? AppMatch.Found)?.app?.label

    @Test
    fun `잘못 들린 앱 이름도 소리가 가까우면 찾는다`() {
        assertEquals("카카오톡", found("가톡"))
        assertEquals("카카오톡", found("카카오택"))
        assertEquals("YouTube", found("유트브"))
        assertEquals("설정", found("설정"))
        assertNull(found("카카오")) // 카카오톡·카카오맵 중 어느 것인지 모른다
        assertNull(found("날씨"))
    }

    @Test
    fun `잘못 들린 앱 이름으로도 바로 연다`() = runTest {
        val phone = FakePhone(mapOf("home" to screenOf("launcher", "홈", button("앱스"))), "home", TEST_APPS)
        val record = CommandRunner(phone, FakeUser(), SafetyPolicy(), { null }).run("가톡 열어")
        assertEquals(Status.DONE, record.status)
        assertEquals(listOf("open:com.kakao.talk"), phone.actions)
    }

    private val chatList = screenOf(
        "com.kakao.talk", "카카오톡",
        group(label("이민승 · 재고증감 업체"), clickable = true),
        group(label("부산권역"), clickable = true),
        button("이모티콘"),
    )

    @Test
    fun `잘못 들린 버튼 이름도 하나로 분명하면 찾는다`() {
        assertEquals("이민승 · 재고증감 업체", chatList.findByLabel("이민성")?.label)
        assertEquals("부산권역", chatList.findByLabel("부산건역")?.label)
        assertNull(chatList.findByLabel("김과장"))
    }
}

class UtteranceTest {
    @Test
    fun `이어질 말로 끝나면 끊긴 것으로 본다`() {
        assertEquals(Ending.UNFINISHED, Utterance.ending("부산권역 단톡방에"))
        assertEquals(Ending.UNFINISHED, Utterance.ending("김과장한테"))
        assertEquals(Ending.UNFINISHED, Utterance.ending("카톡 열어서 부산권역 방에서"))
        assertEquals(Ending.UNFINISHED, Utterance.ending("재고 확인 부탁드린다고,"))
        assertEquals(Ending.UNFINISHED, Utterance.ending("울산지점 재고증감 업체 작성 완료했는지 확인하고"))
    }

    @Test
    fun `명령으로 끝맺었으면 기다리지 않는다`() {
        assertEquals(Ending.FINISHED, Utterance.ending("카톡 열어"))
        assertEquals(Ending.FINISHED, Utterance.ending("김과장한테 10분 늦는다고 보내줘"))
        assertEquals(Ending.FINISHED, Utterance.ending("알람 7시에 맞춰"))
        assertEquals(Ending.FINISHED, Utterance.ending("그만"))
        assertEquals(Ending.FINISHED, Utterance.ending("확인해 주세요."))
    }

    @Test
    fun `이름만 말했으면 잘 모른다`() {
        assertEquals(Ending.UNSURE, Utterance.ending("이민승"))
        assertEquals(Ending.UNSURE, Utterance.ending("YouTube"))
    }
}

class CorrectionsTest {
    private val dict = Corrections(
        listOf("부산 건역 = 부산권역", "이민성 => 이민승", "민승 → 이민승", "# 메모", "", "재고증감"),
    )

    @Test
    fun `단어장대로 고친다`() {
        assertEquals("부산권역 단톡방에 보내줘", dict.apply("부산 건역 단톡방에 보내줘"))
        assertEquals("부산권역 단톡방", dict.apply("부산건역 단톡방"))
        assertEquals("이민승 대화방 열어", dict.apply("이민성 대화방 열어"))
        assertEquals("이민승한테", dict.apply("민승한테"))
        assertEquals("이민승한테", dict.apply("이민승한테")) // 이미 바른 말이면 그대로
        assertEquals("카톡 열어", dict.apply("카톡 열어"))
    }

    @Test
    fun `바른 말은 인식기 힌트가 된다`() {
        assertEquals(listOf("부산권역", "이민승", "재고증감"), dict.words)
        assertFalse(dict.isEmpty)
        assertTrue(Corrections(listOf("재고증감")).isEmpty)
    }
}

class CommandPickerTest {
    private val apps = AppIndex(TEST_APPS)
    private val now = LocalDateTime.of(2026, 12, 8, 14, 0)
    private val chatRoom = screenOf("com.kakao.talk", "카카오톡", button("전송"), button("이모티콘"))

    private fun pick(vararg candidates: String) = kotlinx.coroutines.runBlocking {
        CommandPicker.pick(candidates.toList(), apps, now) { chatRoom }
    }

    @Test
    fun `첫 후보가 되면 그대로 쓴다`() {
        assertEquals("카톡 열어", pick("카톡 열어", "가톡 열어"))
        assertEquals("뒤로 가", pick("뒤로 가", "카톡 열어"))
    }

    @Test
    fun `첫 후보가 안 되면 앱이나 버튼과 맞는 후보를 고른다`() {
        assertEquals("카톡 열어", pick("까똑 여러", "카톡 열어"))
        assertEquals("전송 눌러", pick("그거 눌러", "전송 눌러"))
    }

    @Test
    fun `뜻이 바뀌는 후보는 고르지 않는다`() {
        assertEquals("그 만 해 봐", pick("그 만 해 봐", "그만"))
        assertEquals("김과장한테 보내", pick("김과장한테 보내", "김과장한테 보내줘"))
        assertEquals("", pick())
    }

    @Test
    fun `다른 후보로 고친 것은 기록에 남기고 Claude에게도 알려 준다`() = runTest {
        val phone = FakePhone(mapOf("home" to screenOf("launcher", "홈")), "home", TEST_APPS)
        val record = CommandRunner(phone, FakeUser(), SafetyPolicy(), { null })
            .run("까똑 여러", alternatives = listOf("카톡 열어"))
        assertEquals(listOf("open:com.kakao.talk"), phone.actions)
        assertEquals("카톡 열어", record.command)
        assertTrue(record.trace.first().result.contains("까똑 여러"))

        val message = SystemPrompt.firstMessage("김과장한테 보내줘", "지금", emptyList(), "화면", heardAlso = listOf("김가장한테 보내줘"))
        assertTrue(message.contains("[다르게 들렸을 수 있는 말] 김가장한테 보내줘"))
        assertFalse(SystemPrompt.firstMessage("a", "지금", emptyList(), "화면").contains("다르게 들렸을"))
    }

    @Test
    fun `앱 목록에 없는 이름은 억지로 맞추지 않는다`() {
        val few = AppIndex(listOf(AppEntry("메시지", "com.samsung.android.messaging")))
        assertTrue(few.find("메모", strict = true) !is AppMatch.Found)
    }
}
