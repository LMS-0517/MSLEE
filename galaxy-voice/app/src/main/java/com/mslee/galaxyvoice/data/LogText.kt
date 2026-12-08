package com.mslee.galaxyvoice.data

import com.mslee.galaxyvoice.core.agent.CommandRecord
import com.mslee.galaxyvoice.core.agent.Status
import com.mslee.galaxyvoice.core.agent.Usage
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 기록 한 건과 그때 쓴 모델. */
data class LogEntry(val record: CommandRecord, val model: String?)

/** 기록을 사람이 읽는 글로 바꾼다(목록의 한 줄, 자세히 보기, 공유용). */
object LogText {
    private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("M/d a h:mm", Locale.KOREAN)

    fun statusLabel(status: Status): String = when (status) {
        Status.DONE -> "완료"
        Status.REFUSED -> "거절됨"
        Status.STEP_LIMIT -> "단계 한도"
        Status.TIME_LIMIT -> "시간 한도"
        Status.CANCELLED -> "중단함"
        Status.ERROR -> "실패"
    }

    fun time(millis: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        TIME.format(Instant.ofEpochMilli(millis).atZone(zone))

    /** 목록에 보이는 둘째 줄. */
    fun summary(entry: LogEntry): String {
        val r = entry.record
        val parts = ArrayList<String>()
        parts += statusLabel(r.status)
        when (r.kind) {
            CommandRecord.Kind.FAST -> parts += "빠른 명령"
            CommandRecord.Kind.AGENT -> {
                parts += "${r.steps}단계"
                parts += "%.0f초".format(Locale.US, r.durationMillis / 1000.0)
                if (r.usage.totalInput + r.usage.outputTokens > 0) {
                    parts += "토큰 ${"%,d".format(Locale.US, r.usage.totalInput)}→${"%,d".format(Locale.US, r.usage.outputTokens)}"
                    costUsd(r.usage, entry.model)?.let { parts += "약 $" + "%.3f".format(Locale.US, it) }
                }
            }
            CommandRecord.Kind.NONE -> Unit
        }
        return parts.joinToString(" · ")
    }

    /**
     * 요금 추정(달러). 캐시에서 읽은 입력은 정가의 10%, 캐시에 새로 쓴 입력은 125%로 계산한다.
     * 실제 청구액은 Claude 콘솔이 기준이다.
     */
    fun costUsd(usage: Usage, model: String?): Double? {
        val (inPrice, outPrice) = PRICES[model] ?: return null
        val input = usage.inputTokens + usage.cacheReadTokens * 0.1 + usage.cacheWriteTokens * 1.25
        return (input * inPrice + usage.outputTokens * outPrice) / 1_000_000.0
    }

    /**
     * 기록 한 건의 전체 내용.
     * @param withScreens 단계마다 그때의 화면 글을 넣는다. 문제를 찾는 데는 필요하지만 화면 내용이 드러난다.
     */
    fun detail(entry: LogEntry, withScreens: Boolean, header: String = ""): String = buildString {
        val r = entry.record
        if (header.isNotBlank()) append(header.trim()).append("\n\n")
        append("명령: ").append(r.command).append('\n')
        append("시각: ").append(time(r.startedAtMillis)).append('\n')
        append("결과: ").append(summary(entry)).append('\n')
        entry.model?.takeIf { r.kind == CommandRecord.Kind.AGENT }?.let { append("모델: ").append(it).append('\n') }
        if (r.kind == CommandRecord.Kind.AGENT) {
            append("토큰: 입력 ").append(r.usage.inputTokens)
                .append(", 캐시 읽기 ").append(r.usage.cacheReadTokens)
                .append(", 캐시 쓰기 ").append(r.usage.cacheWriteTokens)
                .append(", 출력 ").append(r.usage.outputTokens).append('\n')
        }
        if (r.spoken.isNotBlank()) append("응답: ").append(r.spoken).append('\n')
        r.error?.let { append("오류: ").append(it).append('\n') }
        if (r.trace.isNotEmpty()) append("\n[단계]\n")
        r.trace.forEachIndexed { i, step ->
            append(i + 1).append(". ").append(step.action).append(if (step.ok) " → 성공" else " → 실패").append('\n')
            if (step.result.isNotBlank()) append("   ").append(step.result.replace("\n", "\n   ")).append('\n')
            if (withScreens && !step.screen.isNullOrBlank()) {
                append("   --- 이때의 화면 ---\n")
                step.screen.lines().forEach { append("   ").append(it).append('\n') }
            }
        }
    }.trimEnd()

    /** 100만 토큰당 입력/출력 가격(달러). */
    private val PRICES = mapOf(
        "claude-opus-5-5" to (4.0 to 20.0),
        "claude-sonnet-5-5" to (2.0 to 10.0),
        "claude-haiku-5-5" to (0.10 to 0.50),
    )
}
