package com.mslee.galaxyvoice.core.agent

import com.mslee.galaxyvoice.core.action.ActionResult
import com.mslee.galaxyvoice.core.action.AppIndex
import com.mslee.galaxyvoice.core.action.AppMatch
import com.mslee.galaxyvoice.core.action.Device
import com.mslee.galaxyvoice.core.action.Direction
import com.mslee.galaxyvoice.core.action.Key
import com.mslee.galaxyvoice.core.safety.SafetyPolicy
import com.mslee.galaxyvoice.core.safety.Verdict
import com.mslee.galaxyvoice.core.screen.Element
import com.mslee.galaxyvoice.core.screen.ScreenSnapshot
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

data class AgentConfig(
    /** 명령 한 건에서 실행할 수 있는 최대 동작 수. */
    val maxSteps: Int = 25,
    /** 명령 한 건의 최대 시간(확인을 기다린 시간 포함). */
    val maxMillis: Long = 240_000,
    /** 연달아 실패할 수 있는 횟수. 넘으면 헛돌지 않고 멈춘다. */
    val maxErrorsInRow: Int = 4,
)

enum class Status { DONE, REFUSED, STEP_LIMIT, TIME_LIMIT, CANCELLED, ERROR }

/** 기록에 남기는 한 단계. [screen]은 그 동작 뒤의 화면(기록 공유 때 선택적으로 포함). */
data class TraceStep(val action: String, val ok: Boolean, val result: String, val screen: String? = null)

data class AgentOutcome(
    val status: Status,
    /** 사용자에게 읽어 줄 말. */
    val spoken: String,
    val steps: Int,
    val usage: Usage,
    val trace: List<TraceStep>,
)

/**
 * 화면 읽기 → Claude → 도구 실행 → 다시 화면 읽기를 되풀이한다.
 * 모든 동작은 실행 전에 [SafetyPolicy]를 거친다.
 */
class AgentLoop(
    private val llm: LlmClient,
    private val device: Device,
    private val user: UserChannel,
    private val policy: SafetyPolicy,
    private val config: AgentConfig = AgentConfig(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val trace = ArrayList<TraceStep>()
    private var usage = Usage()
    private var steps = 0
    private lateinit var screen: ScreenSnapshot
    private lateinit var apps: AppIndex

    /** 이번 명령에서 마지막으로 입력한 글과 그 칸. 전송 확인 질문에 보여 준다. */
    private var lastTyped: String? = null
    private var lastTypedField: String? = null

    /** 취소되었을 때도 그때까지의 기록을 남길 수 있게 바깥에서 읽는다. */
    val traceSoFar: List<TraceStep> get() = trace
    val usageSoFar: Usage get() = usage
    val stepsSoFar: Int get() = steps

    /** @param history 이어지는 대화라면 앞서 주고받은 말(오래된 것부터). */
    suspend fun run(command: String, apps: AppIndex, nowText: String, history: List<Exchange> = emptyList()): AgentOutcome {
        this.apps = apps
        val startedAt = nowMillis()
        screen = device.snapshot()
        val session = llm.newSession(SystemPrompt.TEXT, ToolDefs.ALL)
        user.status("생각하는 중")
        var turn = session.start(SystemPrompt.firstMessage(command, nowText, apps.labels(), screen.render(), history))
        var errorsInRow = 0

        while (true) {
            usage += turn.usage
            if (turn.stop == StopKind.REFUSAL) {
                return outcome(Status.REFUSED, "죄송합니다. 이 요청은 도와드릴 수 없습니다.")
            }
            if (turn.toolCalls.isEmpty()) {
                if (turn.stop == StopKind.MAX_TOKENS) {
                    return outcome(Status.ERROR, "답이 너무 길어져 중간에 끊겼습니다. 명령을 조금 나눠서 말씀해 주세요.")
                }
                return outcome(Status.DONE, turn.text.trim().ifEmpty { "완료했습니다." })
            }
            if (steps >= config.maxSteps) {
                return outcome(Status.STEP_LIMIT, "단계가 너무 많아져서 여기서 멈췄습니다. 어디까지 됐는지 화면을 확인해 주세요.")
            }
            if (nowMillis() - startedAt > config.maxMillis) {
                return outcome(Status.TIME_LIMIT, "시간이 너무 오래 걸려서 여기서 멈췄습니다. 어디까지 됐는지 화면을 확인해 주세요.")
            }

            // 한 번에 한 동작만 실행한다. 동작을 하면 화면 번호가 바뀌어 뒤따르는 호출은 틀린 번호가 되기 때문이다.
            val results = ArrayList<ToolResult>(turn.toolCalls.size)
            turn.toolCalls.forEachIndexed { index, call ->
                if (index > 0) {
                    results += ToolResult(call.id, "실행하지 않았습니다. 한 번에 한 동작만 하고, 새 화면을 본 뒤 다시 호출하세요.", isError = true)
                    return@forEachIndexed
                }
                currentCoroutineContext().ensureActive()
                steps++
                val before = screen.render()
                val step = execute(call)
                errorsInRow = if (step.ok) 0 else errorsInRow + 1
                val shown = screen.render()
                // 동작은 받아들여졌는데 화면이 그대로면 헛눌렸거나 목록 끝일 수 있다. 같은 동작만 되풀이하지 않게 알려 준다.
                val message = if (step.acted && step.ok && shown == before) step.message + UNCHANGED else step.message
                trace += TraceStep(describe(call), step.ok, message, shown)
                results += ToolResult(call.id, message + "\n\n[현재 화면]\n" + shown, isError = !step.ok)
            }
            if (errorsInRow >= config.maxErrorsInRow) {
                return outcome(Status.ERROR, "여러 번 시도했지만 잘 되지 않아 멈췄습니다. 기록을 공유해 주시면 살펴보겠습니다.")
            }
            user.status("생각하는 중")
            turn = session.submitToolResults(results)
        }
    }

    private fun outcome(status: Status, spoken: String) = AgentOutcome(status, spoken, steps, usage, trace.toList())

    /** @param acted 폰에 실제로 동작을 보냈는지(누르기·넘기기·키). 화면이 그대로일 때 알릴지 정하는 데 쓴다. */
    private data class Step(val ok: Boolean, val message: String, val acted: Boolean = false)

    private fun ok(message: String) = Step(true, message)
    private fun fail(message: String) = Step(false, message)

    private suspend fun execute(call: ToolCall): Step = when (call.name) {
        ToolDefs.OPEN_APP -> openApp(call)
        ToolDefs.TAP -> tap(call, long = false)
        ToolDefs.LONG_PRESS -> tap(call, long = true)
        ToolDefs.TYPE_TEXT -> typeText(call)
        ToolDefs.SCROLL -> scroll(call)
        ToolDefs.PRESS -> press(call)
        ToolDefs.WAIT -> waitAndLook(call)
        ToolDefs.ASK_USER -> askUser(call)
        else -> fail("'${call.name}'은(는) 없는 도구입니다.")
    }

    private suspend fun refresh(long: Boolean = false) {
        device.awaitSettle(long)
        screen = device.snapshot()
    }

    private fun result(r: ActionResult, done: String, failed: String, acted: Boolean = false): Step =
        if (r.ok) Step(true, done, acted) else fail(failed + if (r.detail.isNotEmpty()) " (${r.detail})" else "")

    private fun element(call: ToolCall): Element? = call.int("element_id")?.let { screen.element(it) }

    private fun noElement(call: ToolCall) =
        fail("번호 [${call.args["element_id"]}]인 요소가 지금 화면에 없습니다. 아래 [현재 화면]의 번호를 쓰세요.")

    private suspend fun openApp(call: ToolCall): Step {
        val name = call.string("app_name") ?: return fail("app_name이 비어 있습니다.")
        return when (val match = apps.find(name)) {
            is AppMatch.Found -> {
                user.status("${match.app.label} 여는 중")
                val r = device.openApp(match.app)
                refresh(long = true)
                result(r, "${match.app.label} 앱을 열었습니다.", "${match.app.label} 앱을 열지 못했습니다.")
            }
            is AppMatch.Ambiguous ->
                fail("'$name'에 해당하는 앱이 여러 개입니다: ${match.candidates.joinToString(", ") { it.label }}. 정확한 이름으로 다시 호출하세요.")
            AppMatch.NotFound -> fail("'$name' 앱이 설치되어 있지 않습니다. [설치된 앱] 목록의 이름을 쓰세요.")
        }
    }

    private suspend fun tap(call: ToolCall, long: Boolean): Step {
        if (screen.blocked) return fail(SafetyPolicy.BLOCKED_SCREEN)
        var e = element(call) ?: return noElement(call)
        if (!e.masked && !e.node.isEnabled) return fail("[${e.id}]은 지금 비활성 상태라 누를 수 없습니다.")
        var confirmed = false
        when (val verdict = policy.checkTap(e, screen, call.string("purpose"), lastTyped)) {
            is Verdict.Deny -> return fail(verdict.message)
            is Verdict.Confirm -> {
                user.status("확인을 기다리는 중")
                if (!user.confirm(verdict.request)) return ok(DECLINED)
                confirmed = true
                // 답을 기다리는 동안 화면이 바뀌었을 수 있다. 승인받은 바로 그 버튼이 그대로 있을 때만 누른다.
                e = sameElementNow(e) ?: return fail(CHANGED)
            }
            Verdict.Allow -> Unit
        }
        val name = e.label.take(20).ifEmpty { "[${e.id}]" }
        user.status(if (long) "\"$name\" 길게 누르는 중" else "\"$name\" 누르는 중")
        val r = if (long) device.longPress(e) else device.tap(e)
        if (confirmed && r.ok) {
            lastTyped = null
            lastTypedField = null
        }
        refresh()
        val what = if (long) "길게 눌렀습니다" else "눌렀습니다"
        return result(r, "[${e.id}] \"${e.label.take(30)}\"을(를) $what.", "[${e.id}]을(를) 누르지 못했습니다.", acted = true)
    }

    /**
     * 화면을 새로 읽어, 앞서 본 [old]와 같은 요소(같은 앱, 같은 종류·글자·식별자)를 찾는다.
     * 같은 번호에 있으면 그것을, 아니면 화면에 하나뿐일 때만 그것을 돌려준다. 화면은 새로 읽은 것으로 바뀐다.
     */
    private suspend fun sameElementNow(old: Element): Element? {
        val previousApp = screen.packageName
        screen = device.snapshot()
        if (screen.blocked || screen.packageName != previousApp) return null
        fun same(e: Element) =
            e.role == old.role && e.label == old.label && e.node.viewId == old.node.viewId && e.masked == old.masked
        screen.element(old.id)?.takeIf(::same)?.let { return it }
        return screen.elements.filter(::same).singleOrNull()
    }

    private suspend fun typeText(call: ToolCall): Step {
        if (screen.blocked) return fail(SafetyPolicy.BLOCKED_SCREEN)
        val e = element(call) ?: return noElement(call)
        val text = call.args["text"] as? String ?: return fail("text가 없습니다.")
        (policy.checkType(e, screen) as? Verdict.Deny)?.let { return fail(it.message) }
        user.status("입력하는 중")
        val r = device.typeText(e, text)
        if (r.ok) {
            lastTyped = text
            lastTypedField = listOfNotNull(e.label, e.node.viewId?.substringAfterLast('/')).joinToString(" ")
        }
        refresh()
        return result(r, "[${e.id}] 입력칸에 입력했습니다.", "[${e.id}]에 입력하지 못했습니다.")
    }

    private suspend fun scroll(call: ToolCall): Step {
        if (screen.blocked) return fail(SafetyPolicy.BLOCKED_SCREEN)
        val direction = Direction.of(call.string("direction")) ?: return fail("direction은 up, down, left, right 중 하나여야 합니다.")
        val id = call.int("element_id") ?: 0
        val target = if (id == 0) null else screen.element(id) ?: return noElement(call)
        user.status("${direction.label} 넘기는 중")
        val r = device.scroll(direction, target)
        refresh()
        return result(r, "${direction.label} 넘겼습니다.", "더 넘길 수 없습니다. 끝에 닿았거나 넘길 수 없는 화면입니다.", acted = true)
    }

    private suspend fun press(call: ToolCall): Step {
        val key = Key.of(call.string("key")) ?: return fail("key는 back, home, recents, notifications, enter 중 하나여야 합니다.")
        if (screen.blocked && key != Key.HOME) return fail(SafetyPolicy.BLOCKED_SCREEN)
        if (key == Key.ENTER) {
            when (val verdict = policy.checkEnter(screen, lastTypedField, lastTyped)) {
                is Verdict.Deny -> return fail(verdict.message)
                is Verdict.Confirm -> {
                    user.status("확인을 기다리는 중")
                    if (!user.confirm(verdict.request)) return ok(DECLINED)
                    lastTyped = null
                    lastTypedField = null
                }
                Verdict.Allow -> Unit
            }
        }
        user.status("${key.label} 누르는 중")
        val r = device.press(key)
        refresh(long = key == Key.HOME)
        return result(r, "${key.label} 키를 눌렀습니다.", "${key.label} 키를 누르지 못했습니다.", acted = true)
    }

    private suspend fun waitAndLook(call: ToolCall): Step {
        val seconds = (call.int("seconds") ?: 2).coerceIn(1, 10)
        user.status("기다리는 중")
        delay(seconds * 1000L)
        screen = device.snapshot()
        return ok("${seconds}초 기다렸습니다.")
    }

    private suspend fun askUser(call: ToolCall): Step {
        val question = call.string("question") ?: return fail("question이 비어 있습니다.")
        user.status("질문하는 중")
        val answer = user.ask(question)
        screen = device.snapshot()
        return if (answer.isNullOrBlank()) {
            ok("사용자가 답하지 않았습니다. 추측해서 진행하지 말고, 무엇이 필요한지 알리며 마무리하세요.")
        } else {
            ok("사용자의 답: \"$answer\"")
        }
    }

    private fun describe(call: ToolCall): String {
        val e = call.int("element_id")?.takeIf { it != 0 }?.let { "[$it]" } ?: ""
        return when (call.name) {
            ToolDefs.OPEN_APP -> "open_app ${call.string("app_name")}"
            ToolDefs.TAP, ToolDefs.LONG_PRESS -> "${call.name} $e ${call.string("purpose").orEmpty()}".trim()
            ToolDefs.TYPE_TEXT -> "type_text $e \"${(call.args["text"] as? String).orEmpty().take(40)}\""
            ToolDefs.SCROLL -> "scroll ${call.string("direction")} $e".trim()
            ToolDefs.PRESS -> "press ${call.string("key")}"
            ToolDefs.WAIT -> "wait ${call.int("seconds")}"
            ToolDefs.ASK_USER -> "ask_user ${call.string("question")}"
            else -> call.name
        }
    }

    private companion object {
        const val UNCHANGED =
            " 다만 동작 뒤에도 화면에 달라진 것이 없습니다. 눌리지 않았거나 더 넘길 내용이 없을 수 있으니, 같은 동작을 되풀이하지 말고 다른 방법을 쓰세요."
        const val CHANGED =
            "사용자가 승인했지만, 답을 기다리는 동안 화면이 바뀌어 누르지 않았습니다. 아래 [현재 화면]을 다시 보고 판단하세요. 같은 동작이 여전히 맞다면 다시 호출하세요(다시 확인받습니다)."
        const val DECLINED =
            "사용자가 거절해서 실행하지 않았습니다. 이 동작을 다시 시도하지 말고, 하지 않았다고 알리며 마무리하세요."
    }
}
