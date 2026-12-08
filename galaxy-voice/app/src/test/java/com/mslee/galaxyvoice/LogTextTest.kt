package com.mslee.galaxyvoice

import com.mslee.galaxyvoice.core.agent.CommandRecord
import com.mslee.galaxyvoice.core.agent.Status
import com.mslee.galaxyvoice.core.agent.TraceStep
import com.mslee.galaxyvoice.core.agent.Usage
import com.mslee.galaxyvoice.data.LogEntry
import com.mslee.galaxyvoice.data.LogText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LogTextTest {
    private val agent = LogEntry(
        CommandRecord(
            command = "카톡으로 김과장한테 10분 늦는다고 보내줘",
            kind = CommandRecord.Kind.AGENT,
            status = Status.DONE,
            spoken = "보냈습니다.",
            steps = 3,
            usage = Usage(inputTokens = 1_000, outputTokens = 100, cacheReadTokens = 9_000, cacheWriteTokens = 0),
            trace = listOf(
                TraceStep("open_app 카카오톡", true, "카카오톡 앱을 열었습니다.", "앱: 카카오톡\n[1] 항목 \"김과장 · 내일 봐요\""),
                TraceStep("tap [9] 없는 버튼", false, "번호 [9]인 요소가 지금 화면에 없습니다.", "앱: 카카오톡"),
            ),
            startedAtMillis = 1_796_700_000_000,
            durationMillis = 12_400,
        ),
        "claude-opus-5-5",
    )

    @Test
    fun `요금은 캐시에서 읽은 입력을 10퍼센트로 쳐서 추정한다`() {
        // 입력 1,000 + 캐시 읽기 9,000×0.1 = 1,900토큰 × $4, 출력 100토큰 × $20 (100만 토큰당)
        assertEquals(0.0096, LogText.costUsd(agent.record.usage, "claude-opus-5-5")!!, 1e-9)
        // 캐시에 새로 쓴 입력은 125%
        assertEquals(0.005, LogText.costUsd(Usage(0, 0, 0, 1_000), "claude-opus-5-5")!!, 1e-9)
        assertEquals(0.00015, LogText.costUsd(Usage(1_000, 100, 0, 0), "claude-haiku-5-5")!!, 1e-9)
        assertNull(LogText.costUsd(agent.record.usage, null))
        assertNull(LogText.costUsd(agent.record.usage, "모르는 모델"))
    }

    @Test
    fun `목록 한 줄에는 결과와 단계와 토큰과 추정 요금이 보인다`() {
        assertEquals("완료 · 3단계 · 12초 · 토큰 10,000→100 · 약 \$0.010", LogText.summary(agent))
        val fast = LogEntry(CommandRecord("볼륨 올려", CommandRecord.Kind.FAST, Status.DONE, ""), "claude-opus-5-5")
        assertEquals("완료 · 빠른 명령", LogText.summary(fast))
        val stopped = LogEntry(agent.record.copy(status = Status.CANCELLED, usage = Usage()), null)
        assertEquals("중단함 · 3단계 · 12초", LogText.summary(stopped))
    }

    @Test
    fun `자세히 보기는 고를 때만 화면 내용을 넣는다`() {
        val plain = LogText.detail(agent, withScreens = false)
        assertTrue(plain.contains("명령: 카톡으로 김과장한테 10분 늦는다고 보내줘"))
        assertTrue(plain.contains("모델: claude-opus-5-5"))
        assertTrue(plain.contains("1. open_app 카카오톡 → 성공"))
        assertTrue(plain.contains("2. tap [9] 없는 버튼 → 실패"))
        assertFalse(plain.contains("김과장 · 내일 봐요"))

        val full = LogText.detail(agent, withScreens = true, header = "갤럭시 앱 0.1.0 · 시험 기기")
        assertTrue(full.startsWith("갤럭시 앱 0.1.0 · 시험 기기\n\n명령: "))
        assertTrue(full.contains("--- 이때의 화면 ---"))
        assertTrue(full.contains("[1] 항목 \"김과장 · 내일 봐요\""))
    }

    @Test
    fun `오류 내용은 기록에 남는다`() {
        val failed = LogEntry(agent.record.copy(status = Status.ERROR, error = "NETWORK: 연결 끊김"), "claude-opus-5-5")
        assertTrue(LogText.detail(failed, withScreens = false).contains("오류: NETWORK: 연결 끊김"))
        assertTrue(LogText.summary(failed).startsWith("실패 · "))
    }
}
