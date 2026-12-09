package com.mslee.galaxyvoice.core.agent

import com.mslee.galaxyvoice.core.action.ActionResult
import com.mslee.galaxyvoice.core.action.AppIndex
import com.mslee.galaxyvoice.core.action.AppMatch
import com.mslee.galaxyvoice.core.action.Device
import com.mslee.galaxyvoice.core.action.Direction
import com.mslee.galaxyvoice.core.action.Key
import com.mslee.galaxyvoice.core.action.Mark
import com.mslee.galaxyvoice.core.action.MediaAction
import com.mslee.galaxyvoice.core.safety.SafetyPolicy
import com.mslee.galaxyvoice.core.safety.Verdict
import com.mslee.galaxyvoice.core.screen.Element
import com.mslee.galaxyvoice.core.screen.Role
import com.mslee.galaxyvoice.core.screen.ScreenSnapshot
import kotlin.math.roundToInt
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
    /** 명령 한 건에서 화면 사진을 볼 수 있는 횟수. 0이면 사진을 쓰지 않는다. */
    val maxLooks: Int = 6,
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
    /** 명령이 끝난 뒤 뒤에서 돌 일(연속 재생·자동 스크롤)을 맡긴다. 맡을 수 없는 상황이면 false. */
    private val startRoutine: (Routine) -> Boolean = { false },
    /** 자동 스크롤의 기본 간격(초). */
    private val scrollSeconds: () -> Int = { AutoScroll.DEFAULT_SECONDS },
) {
    private val trace = ArrayList<TraceStep>()
    private var usage = Usage()
    private var steps = 0
    private lateinit var screen: ScreenSnapshot
    private lateinit var apps: AppIndex

    /** 이번 명령에서 마지막으로 입력한 글과 그 칸. 전송 확인 질문에 보여 준다. */
    private var lastTyped: String? = null
    private var lastTypedField: String? = null
    private var looks = 0

    /** 가장 최근 화면 사진을 찍은 앱. 사진 뒤에 동작을 하면 지운다(사진 좌표가 더는 맞지 않는다). */
    private var photoApp: String? = null

    /** 방금 눌렀는데 아무 일도 없었던 자리. 같은 자리를 다시 누르면 접근성 클릭 대신 직접 터치한다. */
    private var deadTap: String? = null

    /** 명령을 듣기 직전에 소리가 나고 있었고, 그 뒤로 화면을 건드리지 않았다(지금 조용해도 그 곡은 '재생 중'으로 본다). */
    private var soundHeld = false

    /** 취소되었을 때도 그때까지의 기록을 남길 수 있게 바깥에서 읽는다. */
    val traceSoFar: List<TraceStep> get() = trace
    val usageSoFar: Usage get() = usage
    val stepsSoFar: Int get() = steps

    /**
     * @param history 이어지는 대화라면 앞서 주고받은 말(오래된 것부터).
     * @param heardAlso 음성 인식기가 함께 준 다른 후보(이름을 잘못 들었을 때 참고용).
     * @param byWake 호출어 뒤에 이어 말한 것을 폰 안의 작은 인식기로 받아 적은 명령인지(틀린 글자가 많을 수 있다).
     * @param soundWas 명령을 듣기 직전에 음악·영상 소리가 나고 있었는지. 듣는 동안에는 음악 앱이 잠깐 멈추므로,
     *   지금 조용하다고 해서 "재생 중이 아니다"라고 알리면 Claude가 재생 버튼을 눌러 오히려 멈추게 된다.
     */
    suspend fun run(
        command: String,
        apps: AppIndex,
        nowText: String,
        history: List<Exchange> = emptyList(),
        heardAlso: List<String> = emptyList(),
        soundWas: Boolean = false,
        byWake: Boolean = false,
    ): AgentOutcome {
        this.apps = apps
        soundHeld = soundWas
        val startedAt = nowMillis()
        var soundNow = device.audioPlaying()
        if (soundWas && soundNow == false) {
            // 듣느라 멈췄던 음악이 다시 나올 시간을 조금 준다.
            for (i in 1..SOUND_RESUME_CHECKS) {
                delay(SOUND_RESUME_GAP_MS)
                soundNow = device.audioPlaying()
                if (soundNow != false) break
            }
        }
        screen = device.snapshot()
        val session = llm.newSession(SystemPrompt.TEXT, ToolDefs.ALL)
        user.status("생각하는 중")
        var turn = session.start(
            SystemPrompt.firstMessage(command, nowText, apps.labels(), screen.render(), history, heardAlso, byWake) +
                (if (soundWas && soundNow == false) SOUND_WAS else soundLine(soundNow)),
        )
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
                val soundBefore = device.audioPlaying()
                val step = execute(call)
                errorsInRow = if (step.ok) 0 else errorsInRow + 1
                val shown = screen.render()
                var sound = device.audioPlaying()
                val sameText = step.acted && step.ok && shown == before
                if (sound != null && soundBefore != null && (sameText || sound != soundBefore)) {
                    // 재생은 화면보다 조금 늦게 시작되기도 하고, 확인 질문을 읽고 듣느라 잠깐 멈췄다가 다시 나오기도 한다.
                    // 조금 뒤에 한 번 더 보고, 그때의 상태를 믿는다.
                    delay(SOUND_RECHECK_MS)
                    sound = device.audioPlaying()
                }
                val unchanged = sameText && sound == soundBefore
                // 누른 뒤 글로 된 화면이 그대로면 아이콘만 바뀌었을 수 있다. 화면 사진을 함께 보내 직접 보게 한다.
                val tapped = call.name == ToolDefs.TAP || call.name == ToolDefs.LONG_PRESS || call.name == ToolDefs.TAP_POINT
                // 사진 보기나 기다리기는 '안 눌린 자리' 기억을 지우지 않는다(화면이 바뀌면 어차피 맞지 않는다).
                if (step.acted) soundHeld = false
                if (step.acted) photoApp = null
                if (step.acted) deadTap = if (unchanged && call.name == ToolDefs.TAP) tapKey(call.int("element_id")) else null
                val photo = step.image ?: if (unchanged && tapped) capture() else null
                val message = step.message + when {
                    !step.acted || soundBefore == null || sound == null || sound == soundBefore -> ""
                    sound -> SOUND_STARTED
                    else -> SOUND_STOPPED
                } + (if (unchanged) UNCHANGED else "") +
                    (if (photo != null && step.image == null) PHOTO_ATTACHED else "")
                trace += TraceStep(describe(call), step.ok, message, shown)
                results += ToolResult(
                    call.id,
                    message + "\n\n[현재 화면]\n" + shown + soundLine(sound),
                    isError = !step.ok,
                    imageJpeg = photo,
                )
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
    private data class Step(val ok: Boolean, val message: String, val acted: Boolean = false, val image: String? = null)

    private fun soundLine(playing: Boolean?): String = when (playing) {
        true -> "\n[소리] 지금 폰에서 소리가 재생되고 있습니다."
        false -> "\n[소리] 재생 중인 소리 없음."
        null -> ""
    }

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
        ToolDefs.LOOK -> look()
        ToolDefs.TAP_POINT -> tapPoint(call)
        ToolDefs.MEDIA -> media(call)
        ToolDefs.AUTOPLAY -> autoplay(call)
        ToolDefs.AUTOSCROLL -> autoscroll(call)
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

    private fun tapKey(elementId: Int?): String = "$elementId@${screen.render().hashCode()}"

    private suspend fun tap(call: ToolCall, long: Boolean): Step {
        if (screen.blocked) return fail(SafetyPolicy.BLOCKED_SCREEN)
        var e = element(call) ?: return noElement(call)
        val touch = !long && (call.string("method") == "touch" || deadTap == tapKey(e.id))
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
        val r = if (long) device.longPress(e) else device.tap(e, touch)
        if (confirmed && r.ok) {
            lastTyped = null
            lastTypedField = null
        }
        refresh()
        val what = when {
            long -> "길게 눌렀습니다"
            touch -> "그 자리를 직접 터치해 눌렀습니다"
            else -> "눌렀습니다"
        }
        return result(r, "[${e.id}] \"${e.label.take(30)}\"을(를) $what.", "[${e.id}]을(를) 누르지 못했습니다.", acted = true)
    }

    /**
     * 화면을 새로 읽어, 앞서 본 [old]와 같은 요소(같은 앱, 같은 종류·글자·식별자)를 찾는다.
     * 같은 번호에 있으면 그것을, 아니면 화면에 하나뿐일 때만 그것을 돌려준다. 화면은 새로 읽은 것으로 바뀐다.
     */
    private suspend fun sameElementNow(old: Element): Element? {
        val previousApp = screen.packageName
        screen = device.snapshot()
        if (screen.packageName != previousApp) return null
        return screen.findSame(old)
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

    private suspend fun media(call: ToolCall): Step {
        val action = MediaAction.of(call.string("action")) ?: return fail("action은 play, pause, next, previous 중 하나여야 합니다.")
        user.status("${action.label} 하는 중")
        val r = device.media(action)
        refresh()
        return result(r, "${action.label} 미디어 키를 보냈습니다.", "${action.label}을(를) 하지 못했습니다.")
    }

    private suspend fun autoplay(call: ToolCall): Step {
        screen = device.snapshot()
        if (screen.blocked) return fail(SafetyPolicy.BLOCKED_SCREEN)
        val e = element(call) ?: return noElement(call)
        if (policy.checkTap(e, screen, null) != Verdict.Allow) return fail("이 버튼은 확인이 필요해 연속 재생에 쓸 수 없습니다.")
        val seconds = (call.int("seconds_each") ?: 0).coerceAtLeast(0)
        val playing = device.audioPlaying()
        if (playing == null && seconds == 0) {
            return fail("이 폰에서는 소리가 끝났는지 알 수 없습니다. seconds_each에 한 곡을 들을 시간을 넣어 다시 호출하세요.")
        }
        val routine = AutoPlay.create(device, policy, screen, e, seconds, playingNow = playing == true || soundHeld)
            ?: return fail("이 화면에서 [${e.id}]와 같은 모양의 버튼이 하나뿐이라 차례로 넘길 목록을 찾지 못했습니다. 줄마다 있는 재생 버튼의 번호를 주세요.")
        if (!startRoutine(routine)) return fail("지금은 연속 재생을 맡을 수 없습니다.")
        user.status("연속 재생 준비")
        return ok(
            "연속 재생을 맡았습니다(같은 모양의 버튼 ${routine.found}개 확인). 당신의 답이 끝나면 \"${routine.nowPlaying}\"부터 " +
                "차례로 틀고, 소리가 끝날 때마다 다음 줄을 누릅니다. 재생 버튼을 직접 누르지 말고, 연속 재생을 시작한다고 한 문장으로 답하고 마치세요.",
        )
    }

    private suspend fun autoscroll(call: ToolCall): Step {
        screen = device.snapshot()
        if (screen.blocked) return fail(SafetyPolicy.BLOCKED_SCREEN)
        val direction = Direction.of(call.string("direction")) ?: Direction.DOWN
        val seconds = (call.int("seconds") ?: 0).takeIf { it > 0 } ?: scrollSeconds()
        val routine = AutoScroll(device, screen.packageName, direction, seconds)
        if (!startRoutine(routine)) return fail("지금은 자동 스크롤을 맡을 수 없습니다.")
        return ok(
            "자동 스크롤을 맡았습니다. 당신의 답이 끝나면 ${routine.seconds}초마다 화면을 넘깁니다. 직접 scroll하지 말고, " +
                "자동 스크롤을 시작하며 '그만', '더 빠르게', '더 느리게'로 조절할 수 있다고 한 문장으로 답하고 마치세요.",
        )
    }

    /** 화면 사진을 찍어 요소 번호를 그려 보낸다. 차단 앱 화면은 찍지 않는다. */
    private suspend fun look(): Step {
        if (config.maxLooks <= 0) return fail("화면 사진 보기가 설정에서 꺼져 있습니다. 글로 된 [현재 화면]으로 판단하세요.")
        if (looks >= config.maxLooks) {
            return fail("화면 사진은 명령 한 건에 ${config.maxLooks}번까지만 볼 수 있습니다. 글로 된 [현재 화면]으로 판단하세요.")
        }
        screen = device.snapshot()
        if (screen.blocked) return fail(SafetyPolicy.BLOCKED_SCREEN)
        user.status("화면을 보는 중")
        val image = capture()
            ?: return fail("이 화면은 사진으로 볼 수 없습니다(보안 화면이거나 이 폰에서 지원하지 않음). 글로 된 화면으로 판단하세요.")
        return Step(true, "화면 사진입니다. 빨간 상자 안의 숫자가 아래 [현재 화면]의 요소 번호입니다.", image = image)
    }

    /** 지금 [screen]의 요소 번호를 그린 화면 사진. 차단 앱 화면이거나 횟수를 다 썼으면 null. */
    private suspend fun capture(): String? {
        if (screen.blocked || looks >= config.maxLooks) return null
        val marks = screen.elements
            .filter { it.role != Role.SCROLL && !it.node.bounds.isEmpty }
            .map { Mark(it.id, it.node.bounds) }
        return device.look(marks)?.also {
            looks++
            photoApp = screen.packageName
        }
    }

    /** 사진에는 보이지만 화면 요소로 잡히지 않는 것(웹 팝업의 ✕ 등)을 사진 좌표로 직접 터치한다. */
    private suspend fun tapPoint(call: ToolCall): Step {
        if (screen.blocked) return fail(SafetyPolicy.BLOCKED_SCREEN)
        val app = photoApp ?: return fail(NO_PHOTO)
        val px = call.int("x")
        val py = call.int("y")
        if (px == null || py == null || px < 0 || py < 0) return fail("x와 y에 사진 속 픽셀 좌표(0 이상)를 넣으세요.")
        val scale = device.photoScale().takeIf { it > 0f } ?: 1f
        val x = (px / scale).roundToInt()
        val y = (py / scale).roundToInt()
        screen = device.snapshot()
        if (screen.blocked) return fail(SafetyPolicy.BLOCKED_SCREEN)
        if (screen.packageName != app) {
            photoApp = null
            return fail("사진을 찍은 뒤 다른 앱 화면으로 바뀌었습니다. look으로 다시 보세요.")
        }
        val hit = elementAt(x, y)
        val purpose = call.string("purpose")
        when (val verdict = policy.checkPoint(hit, screen, purpose)) {
            is Verdict.Deny -> return fail(verdict.message)
            is Verdict.Confirm -> {
                user.status("확인을 기다리는 중")
                if (!user.confirm(verdict.request)) return ok(DECLINED)
                // 답을 기다리는 동안 화면이 바뀌었으면 그 자리는 다른 것일 수 있다.
                val before = screen.render()
                screen = device.snapshot()
                if (screen.packageName != app || screen.render() != before) {
                    photoApp = null
                    return fail(CHANGED)
                }
                lastTyped = null
                lastTypedField = null
            }
            Verdict.Allow -> Unit
        }
        user.status("화면을 직접 터치하는 중")
        val r = device.touchAt(x, y)
        refresh()
        val inside = hit?.let { " [${it.id}] \"${it.label.take(30)}\" 영역 안쪽" }.orEmpty()
        return result(
            r,
            "사진의 ($px, $py) 자리$inside 를 직접 터치했습니다. 원하는 대로 됐는지 아래 [현재 화면]으로 확인하고, 글로 알 수 없으면 look으로 보세요.",
            "그 자리를 터치하지 못했습니다.",
            acted = true,
        )
    }

    /** 화면의 (x, y)를 덮는 가장 작은 요소(넘기는 영역 제외). */
    private fun elementAt(x: Int, y: Int): Element? =
        screen.elements
            .filter { it.role != Role.SCROLL && it.node.bounds.contains(x, y) }
            .minByOrNull { it.node.bounds.width.toLong() * it.node.bounds.height }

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
            ToolDefs.MEDIA -> "media ${call.string("action")}"
            ToolDefs.AUTOPLAY -> "autoplay $e ${call.int("seconds_each") ?: 0}초".trim()
            ToolDefs.AUTOSCROLL -> "autoscroll ${call.string("direction")} ${call.int("seconds") ?: 0}초"
            ToolDefs.LOOK -> "look ${call.string("reason").orEmpty()}".trim()
            ToolDefs.TAP_POINT -> "tap_point (${call.int("x")}, ${call.int("y")}) ${call.string("purpose").orEmpty()}".trim()
            else -> call.name
        }
    }

    private companion object {
        const val UNCHANGED =
            " 다만 동작 뒤 글로 된 화면에는 달라진 것이 없습니다. 아이콘 모양만 바뀌었거나(재생↔정지 등) 눌리지 않았거나 " +
                "더 넘길 내용이 없을 수 있습니다. 누를 때마다 켜졌다 꺼지는 버튼이면 다시 누르면 되돌아가니, " +
                "되풀이하기 전에 look으로 화면을 직접 확인하세요. 정말 눌리지 않은 것이면 같은 요소를 method touch로 다시 누르세요."
        const val SOUND_STARTED = " 이 동작 뒤 폰에서 소리 재생이 시작되었습니다."
        const val SOUND_STOPPED = " 이 동작 뒤 폰의 소리 재생이 멈췄습니다."
        const val SOUND_RECHECK_MS = 700L
        const val SOUND_RESUME_CHECKS = 5
        const val SOUND_RESUME_GAP_MS = 200L
        const val SOUND_WAS =
            "\n[소리] 지금은 조용하지만, 명령을 듣기 직전까지 소리가 재생되고 있었습니다(듣는 동안 잠깐 멈춘 것일 수 있습니다)."
        const val PHOTO_ATTACHED = " 누른 뒤의 화면 사진을 함께 보냅니다(빨간 상자의 숫자가 요소 번호)."
        const val CHANGED =
            "사용자가 승인했지만, 답을 기다리는 동안 화면이 바뀌어 누르지 않았습니다. 아래 [현재 화면]을 다시 보고 판단하세요. 같은 동작이 여전히 맞다면 다시 호출하세요(다시 확인받습니다)."
        const val NO_PHOTO =
            "tap_point는 look으로 화면 사진을 본 직후에만 쓸 수 있습니다(사진 뒤에 다른 동작을 했으면 다시 look). 먼저 look을 호출하세요."
        const val DECLINED =
            "사용자가 거절해서 실행하지 않았습니다. 이 동작을 다시 시도하지 말고, 하지 않았다고 알리며 마무리하세요."
    }
}
