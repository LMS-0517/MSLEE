package com.mslee.galaxyvoice.core.agent

import com.mslee.galaxyvoice.core.action.MediaAction
import com.mslee.galaxyvoice.core.action.Device
import com.mslee.galaxyvoice.core.action.Direction
import com.mslee.galaxyvoice.core.safety.SafetyPolicy
import com.mslee.galaxyvoice.core.safety.Verdict
import com.mslee.galaxyvoice.core.screen.Element
import com.mslee.galaxyvoice.core.screen.Role
import com.mslee.galaxyvoice.core.screen.ScreenSnapshot
import kotlinx.coroutines.delay
import kotlin.math.abs

/**
 * 연속 재생. 목록에서 줄마다 있는 재생 버튼을 위에서부터 차례로 누른다.
 * 소리가 끝나면(또는 정해 둔 시간이 지나면) 다음 줄의 버튼을 누르고, 화면 끝에 닿으면 아래로 넘긴다.
 * Claude를 부르지 않고 폰 안에서만 돈다(요금 없음).
 *
 * 한 번 만들면 어디까지 틀었는지 기억한다. [run]이 취소되어도(사용자가 말을 걸어 잠깐 멈춤)
 * 다시 [run]을 부르면 이어서 한다.
 */
class AutoPlay private constructor(
    private val device: Device,
    private val policy: SafetyPolicy,
    private val packageName: String,
    private val shape: Shape,
    /** 한 곡을 듣는 시간(초). 0이면 소리가 끝날 때까지. */
    private val secondsEach: Int,
    private var current: Row,
    /** 처음 시작할 때 [current]를 누를지(false면 이미 재생 중인 곡으로 보고 끝나기를 기다린다). */
    private var tapCurrent: Boolean,
    /** 화면에서 찾은 같은 모양 버튼 수(안내용). */
    val found: Int,
) : Routine {
    override val title: String get() = "연속 재생"
    override val progress: String get() = if (played == 0) nowPlaying else "${played}번째: $nowPlaying"
    /** 같은 줄에 반복되는 버튼의 모양. 글자는 재생 중에 바뀔 수 있어(재생↔일시정지) 넣지 않는다. */
    private data class Shape(val role: Role, val className: String?, val viewId: String?, val left: Int, val right: Int, val height: Int) {
        fun matches(e: Element): Boolean {
            val b = e.node.bounds
            if (e.masked || e.role != role || e.node.className != className || b.isEmpty) return false
            val slack = maxOf(8, (right - left) / 4)
            if (abs(b.left - left) > slack || abs(b.right - right) > slack) return false
            return if (viewId != null) e.node.viewId == viewId else abs(b.height - height) <= maxOf(8, height / 4)
        }
    }

    /** 목록의 한 줄: 그 줄에 적힌 글자들과 화면에서의 높이. */
    private class Row(val words: Set<String>, val before: Set<String>?, val top: Int) {
        val title: String get() = words.joinToString(" ").take(40)
    }

    /** 지금까지 튼 곡 수. */
    var played = 0
        private set

    /** 지금 틀고 있는 줄의 글자(상태창에 보여 준다). */
    val nowPlaying: String get() = current.title

    private var scrolledSinceTap = false

    /** @param onProgress 새 곡을 틀 때마다 불린다. */
    override suspend fun run(onProgress: (Routine) -> Unit): String {
        val onTrack = onProgress
        var misses = 0
        var stuck = 0
        if (!tapCurrent) {
            // 이미 나오고 있는 곡이 끝나기를 기다린다. 듣느라 잠깐 멈췄던 소리가 돌아올 시간을 준다.
            // 그래도 조용하면 재생 키를 한 번 보내 본다. 곡을 다시 누르면 처음부터 시작해 끊겨 들린다.
            if (awaitSound(RESUME_WAIT_MS) || resumeByKey()) {
                onTrack(this)
                awaitEnd()?.let { return it }
            } else {
                tapCurrent = true // 돌아오지 않았으면 그 곡부터 다시 튼다
            }
        }
        while (played < MAX_TRACKS) {
            val screen = device.snapshot()
            leftApp(screen)?.let { return it }
            val buttons = screen.elements.filter(shape::matches).sortedBy { it.node.bounds.top }
            if (buttons.isEmpty()) return "재생 목록이 화면에 보이지 않아 연속 재생을 마칩니다."
            val rows = buttons.mapIndexed { i, b -> rowOf(screen, b, buttons.getOrNull(i - 1)) }
            val at = locate(rows)
            val index = if (tapCurrent) at.takeIf { it >= 0 } ?: 0 else at + 1
            val target = buttons.getOrNull(index)
            if (target == null) {
                // 화면에 보이는 것은 다 틀었다. 아래로 넘겨 본다.
                if (++stuck > MAX_STUCK) return "목록 끝까지 재생했습니다."
                device.scroll(Direction.DOWN, null)
                device.awaitSettle()
                scrolledSinceTap = true
                delay(SCROLL_REST_MS)
                continue
            }
            if (policy.checkTap(target, screen, null) != Verdict.Allow) return "확인이 필요한 버튼이 있어 연속 재생을 마칩니다."
            val r = device.tap(target)
            if (!r.ok) return "버튼을 누르지 못해 연속 재생을 마칩니다."
            tapCurrent = false
            scrolledSinceTap = false
            stuck = 0
            current = rows[index]
            played++
            onTrack(this)
            device.awaitSettle()
            if (device.audioPlaying() != null && !awaitSound(START_WAIT_MS)) {
                // 눌렸다고 하고 소리가 안 난다. 그 자리를 직접 터치해 한 번 더 눌러 본다.
                val fresh = device.snapshot()
                leftApp(fresh)?.let { return it }
                val again = fresh.findSame(target)
                    ?: return "재생 버튼이 바뀌어 연속 재생을 마칩니다."
                if (policy.checkTap(again, fresh, null) != Verdict.Allow) return "확인이 필요한 버튼이 있어 연속 재생을 마칩니다."
                val retryRow = wordsOf(fresh, again, shape)
                if (retryRow != current.words) return "재생 목록이 바뀌어 연속 재생을 마칩니다."
                device.tap(again, touch = true)
                if (!awaitSound(START_WAIT_MS)) {
                    if (++misses >= MAX_MISSES) return "재생이 시작되지 않아 연속 재생을 마칩니다."
                    continue
                }
            }
            misses = 0
            awaitEnd()?.let { return it }
        }
        return "많이 재생해서 연속 재생을 마칩니다."
    }

    private fun leftApp(screen: ScreenSnapshot): String? =
        if (screen.blocked || screen.packageName != packageName) "다른 화면으로 넘어가 연속 재생을 마칩니다." else null

    /** 방금 튼 줄이 지금 화면의 몇 번째인지. 못 찾으면 -1. */
    private fun locate(rows: List<Row>): Int {
        val same = rows.indices.filter { alike(rows[it].words, current.words) }
        // 같은 제목이 두 번 나오는 목록이 있다. 바로 윗줄까지 같은 것을 먼저 고른다.
        same.firstOrNull { i -> current.before != null && rows[i].before?.let { alike(it, current.before!!) } == true }?.let { return it }
        same.firstOrNull()?.let { return it }
        // 재생 중에 줄의 글자가 통째로 바뀌는 앱도 있다. 화면을 넘기지 않았다면 같은 높이의 줄이 그 줄이다.
        if (scrolledSinceTap) return -1
        return rows.indices.minByOrNull { abs(rows[it].top - current.top) }
            ?.takeIf { abs(rows[it].top - current.top) <= shape.height } ?: -1
    }

    private suspend fun resumeByKey(): Boolean {
        if (device.audioPlaying() == null) return false
        if (!device.media(MediaAction.PLAY).ok) return false
        if (!awaitSound(RESUME_WAIT_MS)) return false
        // 다른 앱의 소리가 돌아왔을 수 있다. 화면이 그대로일 때만 이어 간다.
        return leftApp(device.snapshot()) == null
    }

    /** 소리가 날 때까지 기다린다. 그 시간 안에 나면 true. 소리 상태를 알 수 없는 폰이면 바로 false. */
    private suspend fun awaitSound(limitMs: Long): Boolean {
        var waited = 0L
        while (true) {
            val playing = device.audioPlaying()
            if (playing == true) return true
            if (playing == null || waited >= limitMs) return false
            delay(POLL_MS)
            waited += POLL_MS
        }
    }

    /** 곡이 끝날 때까지 기다린다. 그 사이 다른 앱으로 넘어갔으면 끝난 까닭을 돌려준다. */
    private suspend fun awaitEnd(): String? {
        var silent = 0
        var polls = 0
        val limit = if (secondsEach > 0) secondsEach * 1000L / POLL_MS else MAX_TRACK_MS / POLL_MS
        while (polls < limit) {
            delay(POLL_MS)
            polls++
            when (device.audioPlaying()) {
                true -> silent = 0
                false -> if (++silent >= SILENT_POLLS) return null
                null -> if (secondsEach <= 0) return "이 폰에서는 소리가 끝났는지 알 수 없어 연속 재생을 마칩니다."
            }
            if (polls % CHECK_APP_EVERY == 0) leftApp(device.snapshot())?.let { return it }
        }
        return null
    }

    companion object {
        const val POLL_MS = 500L
        const val SILENT_POLLS = 4 // 2초 동안 조용하면 끝난 것으로 본다
        const val START_WAIT_MS = 6_000L
        const val RESUME_WAIT_MS = 2_500L
        const val SCROLL_REST_MS = 400L
        const val CHECK_APP_EVERY = 10
        const val MAX_STUCK = 2
        const val MAX_MISSES = 3
        const val MAX_TRACKS = 300
        const val MAX_TRACK_MS = 30 * 60_000L

        /**
         * [first]와 같은 모양의 버튼이 화면에 둘 이상 있을 때만 만든다(없으면 차례로 누를 목록이 아니다).
         * @param playingNow 지금 [first]의 곡이 이미 나오고 있는지. 그렇다면 그 곡이 끝난 뒤 다음 줄부터 누른다.
         */
        fun create(
            device: Device,
            policy: SafetyPolicy,
            screen: ScreenSnapshot,
            first: Element,
            secondsEach: Int,
            playingNow: Boolean,
        ): AutoPlay? {
            if (screen.blocked || first.masked || first.node.bounds.isEmpty) return null
            val b = first.node.bounds
            val shape = Shape(first.role, first.node.className, first.node.viewId, b.left, b.right, b.height)
            val buttons = screen.elements.filter(shape::matches).sortedBy { it.node.bounds.top }
            val index = buttons.indexOfFirst { it.id == first.id }
            if (buttons.size < 2 || index < 0) return null
            val row = rowOf(screen, first, buttons.getOrNull(index - 1), shape)
            return AutoPlay(device, policy, screen.packageName, shape, secondsEach.coerceIn(0, 3600), row, !playingNow, buttons.size)
        }

        private fun wordsOf(screen: ScreenSnapshot, button: Element, shape: Shape): Set<String> {
            val b = button.node.bounds
            val others = screen.elements.filter { e ->
                val o = e.node.bounds
                e.id != button.id && !shape.matches(e) && e.role != Role.SCROLL && !e.masked && e.label.isNotBlank() &&
                    o.centerY in b.top..b.bottom && o.height <= b.height * 3
            }.map { it.label.trim() }
            return others.toSet().ifEmpty { setOf(button.label.trim()) }
        }

        private fun rowOf(screen: ScreenSnapshot, button: Element, above: Element?, shape: Shape) =
            Row(wordsOf(screen, button, shape), above?.let { wordsOf(screen, it, shape) }, button.node.bounds.top)

        /** 두 줄이 같은 줄인지. 재생 시간처럼 글자 하나쯤 달라져도 같은 줄로 본다. */
        private fun alike(a: Set<String>, b: Set<String>): Boolean {
            if (a.isEmpty() || b.isEmpty()) return false
            val shared = a.count { it in b }
            return shared > 0 && shared * 2 > maxOf(a.size, b.size)
        }
    }

    private fun rowOf(screen: ScreenSnapshot, button: Element, above: Element?) = rowOf(screen, button, above, shape)
}
