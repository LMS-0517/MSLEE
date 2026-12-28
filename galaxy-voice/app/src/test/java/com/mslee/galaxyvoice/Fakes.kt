package com.mslee.galaxyvoice

import com.mslee.galaxyvoice.core.action.ActionResult
import com.mslee.galaxyvoice.core.action.AppEntry
import com.mslee.galaxyvoice.core.action.Device
import com.mslee.galaxyvoice.core.action.Direction
import com.mslee.galaxyvoice.core.action.Key
import com.mslee.galaxyvoice.core.action.VolumeChange
import com.mslee.galaxyvoice.core.agent.LlmClient
import com.mslee.galaxyvoice.core.agent.LlmSession
import com.mslee.galaxyvoice.core.agent.LlmTurn
import com.mslee.galaxyvoice.core.agent.StopKind
import com.mslee.galaxyvoice.core.agent.ToolCall
import com.mslee.galaxyvoice.core.agent.ToolResult
import com.mslee.galaxyvoice.core.agent.ToolSpec
import com.mslee.galaxyvoice.core.agent.Usage
import com.mslee.galaxyvoice.core.agent.UserChannel
import com.mslee.galaxyvoice.core.safety.BlockedApps
import com.mslee.galaxyvoice.core.safety.ConfirmRequest
import com.mslee.galaxyvoice.core.screen.Bounds
import com.mslee.galaxyvoice.core.screen.Element
import com.mslee.galaxyvoice.core.screen.ScreenReader
import com.mslee.galaxyvoice.core.screen.ScreenSnapshot
import com.mslee.galaxyvoice.core.screen.UiNode

class FakeNode(
    override val className: String? = "android.view.View",
    override val text: String? = null,
    override val contentDescription: String? = null,
    override val hint: String? = null,
    override val viewId: String? = null,
    override val isClickable: Boolean = false,
    override val isLongClickable: Boolean = false,
    override val isEditable: Boolean = false,
    override val isScrollable: Boolean = false,
    override val isCheckable: Boolean = false,
    override val isChecked: Boolean = false,
    override val isSelected: Boolean = false,
    override val isEnabled: Boolean = true,
    override val isPassword: Boolean = false,
    override val isVisible: Boolean = true,
    override val bounds: Bounds = Bounds(0, 0, 200, 80),
    override val children: List<UiNode> = emptyList(),
) : UiNode

fun group(vararg children: UiNode, clickable: Boolean = false, scrollable: Boolean = false) =
    FakeNode(className = "android.view.ViewGroup", isClickable = clickable, isScrollable = scrollable, children = children.toList())

fun label(text: String) = FakeNode(className = "android.widget.TextView", text = text)

fun button(text: String? = null, desc: String? = null, id: String? = null, enabled: Boolean = true) =
    FakeNode(className = "android.widget.Button", text = text, contentDescription = desc, viewId = id, isClickable = true, isEnabled = enabled)

fun icon(desc: String? = null, id: String? = null) =
    FakeNode(className = "android.widget.ImageView", contentDescription = desc, viewId = id, isClickable = true)

fun input(hint: String? = null, text: String? = null, id: String? = null) =
    FakeNode(className = "android.widget.EditText", hint = hint, text = text, viewId = id, isEditable = true, isClickable = true)

fun password(hint: String? = "비밀번호", text: String? = "hunter2") =
    FakeNode(className = "android.widget.EditText", hint = hint, text = text, isEditable = true, isPassword = true, isClickable = true)

fun screenOf(pkg: String, app: String, vararg nodes: UiNode): ScreenSnapshot =
    ScreenReader().read(group(*nodes), pkg, app)

/** 대본대로 답하는 가짜 Claude. 받은 메시지와 도구 결과를 모두 기억한다. */
class FakeLlm(private val turns: List<LlmTurn>) : LlmClient {
    val userMessages = ArrayList<String>()
    val toolResults = ArrayList<List<ToolResult>>()
    var system: String = ""
    var tools: List<ToolSpec> = emptyList()
    private var next = 0

    override fun newSession(system: String, tools: List<ToolSpec>): LlmSession {
        this.system = system
        this.tools = tools
        return object : LlmSession {
            override suspend fun start(userText: String): LlmTurn {
                userMessages += userText
                return turns[next++]
            }

            override suspend fun submitToolResults(results: List<ToolResult>): LlmTurn {
                toolResults += results
                return turns[next++]
            }
        }
    }

    companion object {
        private var seq = 0
        fun call(name: String, vararg args: Pair<String, Any?>) =
            LlmTurn("", listOf(ToolCall("call_${++seq}", name, mapOf(*args))), StopKind.TOOL_USE, Usage(100, 10, 0, 0))

        fun say(text: String, stop: StopKind = StopKind.END) = LlmTurn(text, emptyList(), stop, Usage(100, 10, 0, 0))
    }
}

/** 화면 여러 장을 가진 가짜 폰. 동작이 오면 [onAction]이 다음 화면 이름을 정한다. */
class FakePhone(
    private val screens: Map<String, ScreenSnapshot>,
    start: String,
    private val apps: List<AppEntry> = emptyList(),
    private val blockedApps: BlockedApps = BlockedApps(),
    private val onAction: FakePhone.(String) -> String? = { null },
) : Device {
    var current: String = start
    val actions = ArrayList<String>()
    var failNext = false

    private fun act(description: String): ActionResult {
        actions += description
        if (failNext) {
            failNext = false
            return ActionResult.fail("가짜 실패")
        }
        onAction(description)?.let { current = it }
        return ActionResult.OK
    }

    override fun installedApps(): List<AppEntry> = apps

    override suspend fun snapshot(): ScreenSnapshot {
        val s = screens.getValue(current)
        return if (blockedApps.isBlocked(s.packageName, s.appLabel)) ScreenSnapshot.blocked(s.packageName, s.appLabel) else s
    }

    override suspend fun awaitSettle(long: Boolean) = Unit
    override suspend fun tap(element: Element, touch: Boolean) = act((if (touch) "touch:" else "tap:") + element.label)
    override suspend fun longPress(element: Element) = act("long:${element.label}")
    override suspend fun typeText(element: Element, text: String) = act("type:${element.label}=$text")
    override suspend fun scroll(direction: Direction, element: Element?) = act("scroll:${direction.id}")
    override suspend fun press(key: Key) = act("press:${key.id}")
    override suspend fun openApp(app: AppEntry) = act("open:${app.packageName}")
    override suspend fun setVolume(change: VolumeChange) = act("volume:$change")
    override suspend fun setFlashlight(on: Boolean) = act("flash:$on")
    override suspend fun setAlarm(hour: Int, minute: Int) = act("alarm:$hour:$minute")
    override suspend fun setTimer(seconds: Int) = act("timer:$seconds")

    /** 화면 사진(가짜). null이면 찍을 수 없는 폰. */
    var photo: String? = null
    val looks = ArrayList<List<Int>>()
    var playing: Boolean? = null
    var keyboard = false

    override suspend fun look(marks: List<com.mslee.galaxyvoice.core.action.Mark>): String? {
        looks += marks.map { it.id }
        return photo
    }

    /** 사진이 실제 화면보다 줄어든 비율(가짜). */
    var scale = 1f
    override fun photoScale(): Float = scale
    override suspend fun touchAt(x: Int, y: Int) = act("point:$x,$y")

    override suspend fun media(action: com.mslee.galaxyvoice.core.action.MediaAction) = act("media:${action.id}")
    /** 앞으로 '소리 남'으로 답할 횟수. null이면 [playing] 값을 그대로 답한다(곡이 얼마 뒤 끝나는 것을 흉내 낸다). */
    var soundPolls: Int? = null

    override fun audioPlaying(): Boolean? {
        val left = soundPolls ?: return playing
        if (left > 0) soundPolls = left - 1
        return left > 0
    }

    override suspend fun glide(direction: Direction, percent: Int) = act("glide:${direction.id}:$percent")

    /** 연락처(가짜). null이면 연락처 권한이 없는 폰. */
    var contacts: List<com.mslee.galaxyvoice.core.action.Contact>? = emptyList()
    /** 전화 권한이 없어 번호만 채운 전화 화면을 여는 폰. */
    var dialerOnly = false
    var batteryState: com.mslee.galaxyvoice.core.action.Battery? = com.mslee.galaxyvoice.core.action.Battery(80, false)
    /** 연락처를 찾은 이름(어디로도 보내지 않는지 확인용). */
    val contactQueries = ArrayList<String>()

    override suspend fun openUri(uri: String, packageName: String?) = act("uri:${packageName ?: "-"}:$uri")
    override suspend fun openSettings(page: com.mslee.galaxyvoice.core.action.SettingsPage) = act("settings:$page")
    override suspend fun globalAction(action: com.mslee.galaxyvoice.core.action.GlobalAction) = act("global:$action")
    override suspend fun findContacts(name: String): com.mslee.galaxyvoice.core.action.ContactLookup {
        contactQueries += name
        val all = contacts ?: return com.mslee.galaxyvoice.core.action.ContactLookup.NoPermission
        return com.mslee.galaxyvoice.core.action.ContactLookup.Found(all.filter { it.name.contains(name) })
    }
    override suspend fun call(number: String): ActionResult {
        val r = act("call:$number")
        return if (r.ok && dialerOnly) ActionResult(true, com.mslee.galaxyvoice.core.action.DIALER_ONLY) else r
    }
    override suspend fun composeSms(number: String, body: String) = act("sms:$number:$body")
    override fun battery() = batteryState
    override fun keyboardShowing(): Boolean = keyboard
}

class FakeUser(private val confirmAnswer: Boolean = true, private val askAnswer: String? = null) : UserChannel {
    val statuses = ArrayList<String>()
    val confirms = ArrayList<ConfirmRequest>()
    val questions = ArrayList<String>()

    override fun status(text: String) { statuses += text }
    override suspend fun confirm(request: ConfirmRequest): Boolean { confirms += request; return confirmAnswer }
    override suspend fun ask(question: String): String? { questions += question; return askAnswer }
}
