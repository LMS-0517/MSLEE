package com.mslee.galaxyvoice.core.agent

import com.mslee.galaxyvoice.core.action.AppIndex
import com.mslee.galaxyvoice.core.action.ContactLookup
import com.mslee.galaxyvoice.core.action.DIALER_ONLY
import com.mslee.galaxyvoice.core.action.GlobalAction
import com.mslee.galaxyvoice.core.action.Device
import com.mslee.galaxyvoice.core.action.Direction
import com.mslee.galaxyvoice.core.safety.Category
import com.mslee.galaxyvoice.core.safety.ConfirmRequest
import com.mslee.galaxyvoice.core.safety.SafetyPolicy
import com.mslee.galaxyvoice.core.safety.Verdict
import kotlinx.coroutines.CancellationException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 명령 한 건의 처리 결과. 폰 안의 기록에 남는다. */
data class CommandRecord(
    val command: String,
    val kind: Kind,
    val status: Status,
    /** 사용자에게 읽어 줄 말. 비어 있으면 말하지 않는다(뒤로·볼륨처럼 결과가 눈에 보이는 명령). */
    val spoken: String,
    val steps: Int = 0,
    val usage: Usage = Usage(),
    val trace: List<TraceStep> = emptyList(),
    val startedAtMillis: Long = 0,
    val durationMillis: Long = 0,
    /** 오류가 났을 때의 기술적인 내용(기록 공유용). */
    val error: String? = null,
    /** 비서에게 한 말이 아닌 것(혼잣말·주변 소리)으로 보고 아무것도 하지 않았다. */
    val ignored: Boolean = false,
    /** 확인 질문에 사용자가 "아니"라고 해서 하지 않았다(이어 말하기·동작 묶음은 여기서 멈춘다). */
    val declined: Boolean = false,
) {
    enum class Kind { FAST, AGENT, NONE }
}

/**
 * 인식된 문장 한 줄을 받아 처리한다: 빠른 명령이면 바로 실행하고, 아니면 Claude에게 맡긴다.
 *
 * @param llm API 키가 없으면 null을 돌려준다.
 * @param onRecord 끝날 때마다(취소 포함) 한 번 불린다.
 */
class CommandRunner(
    private val device: Device,
    private val user: UserChannel,
    private val policy: SafetyPolicy,
    private val llm: () -> LlmClient?,
    private val config: () -> AgentConfig = { AgentConfig() },
    private val now: () -> LocalDateTime = LocalDateTime::now,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val onRecord: (CommandRecord) -> Unit = {},
    /** 명령이 끝난 뒤 뒤에서 돌 일(연속 재생·자동 스크롤)을 맡긴다. 맡을 수 없으면 false. */
    private val startRoutine: (Routine) -> Boolean = { false },
    private val scrollSeconds: () -> Int = { AutoScroll.DEFAULT_SECONDS },
    /** 사용자가 등록한 자주 쓰는 동작(이름을 말하면 차례로 실행한다). */
    private val shortcuts: () -> List<Shortcut> = { emptyList() },
) {
    /** 지금 돌고 있는 Claude 루프(취소·오류 때 거기까지의 기록을 남기려고 둔다). */
    private var loop: AgentLoop? = null

    /**
     * @param history 이어지는 대화라면 앞서 주고받은 말(오래된 것부터). Claude가 맡는 명령에만 쓰인다.
     * @param alternatives 음성 인식기가 함께 준 다른 후보. 첫 후보로는 앱·버튼을 못 찾는데 다른 후보로 찾으면
     *   그 후보를 쓴다([CommandPicker]). Claude에게도 "다르게 들렸을 수 있는 말"로 알려 준다.
     * @param soundWas 명령을 듣기 직전에 음악·영상 소리가 나고 있었는지([AgentLoop.run] 참고).
     * @param byWake "갤럭시"라고 부른 뒤 이어 말한 것을 폰 안의 작은 인식기로 받아 적은 명령인지.
     */
    suspend fun run(
        rawCommand: String,
        history: List<Exchange> = emptyList(),
        alternatives: List<String> = emptyList(),
        soundWas: Boolean = false,
        byWake: Boolean = false,
    ): CommandRecord {
        val startedAt = nowMillis()
        var command = FastCommands.stripWakeName(rawCommand)
        val notes = ArrayList<TraceStep>()
        loop = null
        fun finish(record: CommandRecord): CommandRecord =
            record.copy(
                startedAtMillis = startedAt,
                durationMillis = nowMillis() - startedAt,
                trace = notes + record.trace,
            ).also(onRecord)

        try {
            if (command.isBlank()) {
                return finish(CommandRecord(rawCommand, CommandRecord.Kind.NONE, Status.DONE, "네, 말씀하세요."))
            }
            Shortcuts.match(command, shortcuts())?.let { return finish(runShortcut(command, it)) }
            val apps = AppIndex(device.installedApps())
            if (alternatives.isNotEmpty() && !FastCommands.isNegative(command)) {
                val picked = FastCommands.stripWakeName(
                    CommandPicker.pick(listOf(rawCommand) + alternatives, apps, now()) { device.snapshot() },
                )
                if (picked.isNotBlank() && picked != command) {
                    notes += TraceStep("음성 후보", true, "\"$command\" 대신 \"$picked\"(앱·버튼 이름이 맞는 후보)")
                    command = picked
                }
            }
            val heardAlso = (listOf(FastCommands.stripWakeName(rawCommand)) + alternatives.map(FastCommands::stripWakeName))
                .filter { it.isNotBlank() && it != command }
                .distinct()
                .take(MAX_HEARD_ALSO)
            return finish(handle(command, apps, history, heardAlso, soundWas, byWake, notes))
        } catch (e: CancellationException) {
            finish(agentRecord(command, loop, Status.CANCELLED, "", null))
            throw e
        } catch (e: LlmException) {
            return finish(agentRecord(command, loop, Status.ERROR, aiFailed(e, command), "${e.kind}: ${Redact.secrets(e.message.orEmpty())}"))
        } catch (e: Exception) {
            return finish(
                agentRecord(command, loop, Status.ERROR, "처리하는 중에 문제가 생겼습니다. 기록을 공유해 주시면 살펴보겠습니다.", Redact.secrets(e.toString())),
            )
        }
    }

    /** 명령 한 줄 처리: 빠른 명령 → 이어 말하기 → Claude 순서. 동작 묶음의 각 단계도 이것으로 처리한다. */
    private suspend fun handle(
        command: String,
        apps: AppIndex,
        history: List<Exchange>,
        heardAlso: List<String>,
        soundWas: Boolean,
        byWake: Boolean,
        notes: MutableList<TraceStep>,
    ): CommandRecord {
        when (val fast = FastCommands.parse(command, apps, now())) {
            null -> FastCommands.parseChain(command, apps, now())?.let { return runChain(command, it, apps) }
            // 화면에서 그 글자의 버튼을 딱 하나 찾았을 때만 바로 누른다. 못 찾으면 Claude가 화면을 보고 판단한다.
            is FastCommand.TapLabel -> tapByLabel(command, fast.label)?.let { return it }
            // 켜고 끄기는 Claude가 화면에서 직접 누를 수 있다. Claude를 쓸 수 없을 때만 그 설정 화면을 열어 준다.
            is FastCommand.OpenSettings -> if (fast.toggle == null || llm() == null) return runFast(command, fast, apps)
            // 이름으로 전화·문자: 연락처를 읽을 수 없으면 Claude가 전화·문자 앱 화면에서 찾는다(v0.1.x와 같은 방식,
            // 통화·전송 직전 확인은 그대로). Claude도 없으면 번호로 말해 달라고 한다.
            is FastCommand.Call -> if (!needsScreenLookup(fast.to) || llm() == null) return runFast(command, fast, apps)
            is FastCommand.Sms -> if (!needsScreenLookup(fast.to) || llm() == null) return runFast(command, fast, apps)
            // 미디어 키가 먹지 않으면(받을 음악 앱이 없음) Claude가 화면을 보고 직접 틀거나 넘긴다.
            is FastCommand.Media -> {
                val record = runFast(command, fast, apps)
                if (record.status == Status.DONE || llm() == null) return record
                notes += TraceStep("미디어 키 ${fast.action.label}", false, record.spoken + " → Claude에게 넘김")
            }
            else -> return runFast(command, fast, apps)
        }
        val client = llm() ?: return CommandRecord(
            command, CommandRecord.Kind.AGENT, Status.ERROR,
            "이 명령은 Claude가 필요한데 API 키가 아직 없습니다. 갤럭시 앱의 설정에서 키를 입력해 주세요. " + Suggest.forCommand(command),
            error = "NO_KEY",
        )
        val agent = AgentLoop(client, device, user, policy, config(), nowMillis, startRoutine, scrollSeconds).also { loop = it }
        val out = agent.run(command, apps, now().format(NOW_FORMAT), history, heardAlso, soundWas, byWake)
        val shrugged = out.status == Status.DONE && out.spoken.trim().trim('.', ' ') == SystemPrompt.IGNORE
        // 버튼을 누르지 않고 들은 말(이어 들은 말, 호출어로 시작한 말)만 조용히 넘긴다.
        // 버튼을 눌러 직접 시킨 첫 명령은 못 알아들었다고 알려 다시 말하게 한다.
        val ignored = shrugged && out.steps == 0 && (history.isNotEmpty() || byWake)
        val spoken = when {
            ignored -> ""
            shrugged -> "무슨 말씀인지 잘 알아듣지 못했습니다. 다시 한번 말씀해 주세요."
            // 시킨 일이 잘 됐으면 말없이 넘어간다. (완료) 뒤에 덧붙인 말이 있으면 그것만 읽는다.
            else -> quietWhenDone(out.spoken)
        }
        return CommandRecord(
            command, CommandRecord.Kind.AGENT, out.status, spoken,
            out.steps, out.usage, out.trace, ignored = ignored,
        )
    }

    private suspend fun needsScreenLookup(party: Party): Boolean =
        party is Party.Name && device.findContacts(party.name) is ContactLookup.NoPermission

    /** Claude를 쓸 수 없을 때의 안내: 왜 안 되는지 + AI 없이 되는 명령. */
    private fun aiFailed(e: LlmException, command: String): String = when (e.kind) {
        LlmException.Kind.BAD_REQUEST, LlmException.Kind.OTHER -> e.spoken()
        else -> e.spoken() + " " + Suggest.forCommand(command)
    }

    /** "카톡 열고 볼륨 올려": 차례로 실행하고, 하나라도 안 되면 거기서 멈춘다. */
    private suspend fun runChain(command: String, parts: List<Pair<String, FastCommand>>, apps: AppIndex): CommandRecord {
        val traces = ArrayList<TraceStep>()
        val said = ArrayList<String>()
        parts.forEachIndexed { i, (text, cmd) ->
            user.status("${i + 1}/${parts.size} $text")
            val r = runFast(text, cmd, apps)
            traces += r.trace
            if (r.status != Status.DONE || r.declined) {
                val why = if (r.declined) "하지 않아 여기서 멈췄습니다." else "멈췄습니다. ${r.spoken}".trim()
                return CommandRecord(
                    command, CommandRecord.Kind.FAST, if (r.declined) Status.DONE else Status.ERROR,
                    "${i + 1}번째 ‘$text’에서 $why", steps = i + 1, trace = traces, declined = r.declined,
                )
            }
            if (r.spoken.isNotBlank()) said += r.spoken
            if (i < parts.lastIndex) device.awaitSettle(long = cmd.opensScreen())
        }
        return CommandRecord(command, CommandRecord.Kind.FAST, Status.DONE, said.joinToString(" "), steps = parts.size, trace = traces)
    }

    /** 자주 쓰는 동작 실행. 각 단계는 평소 명령처럼(확인 포함) 처리하고, 안 되면 어디서 멈췄는지 알린다. */
    private suspend fun runShortcut(command: String, shortcut: Shortcut): CommandRecord {
        val apps = AppIndex(device.installedApps())
        val traces = ArrayList<TraceStep>()
        val said = ArrayList<String>()
        var usage = Usage()
        var steps = 0
        var usedAi = false
        shortcut.steps.forEachIndexed { i, step ->
            user.status("‘${shortcut.name}’ ${i + 1}/${shortcut.steps.size}: $step")
            val notes = ArrayList<TraceStep>()
            loop = null
            val r = try {
                handle(step, apps, emptyList(), emptyList(), soundWas = false, byWake = false, notes = notes)
            } catch (e: LlmException) {
                agentRecord(step, loop, Status.ERROR, aiFailed(e, step), "${e.kind}: ${Redact.secrets(e.message.orEmpty())}")
            }
            traces += TraceStep("동작 묶음 ${i + 1}단계", r.status == Status.DONE && !r.declined, step)
            traces += notes + r.trace
            usage += r.usage
            steps += r.steps
            if (r.kind == CommandRecord.Kind.AGENT) usedAi = true
            if (r.status != Status.DONE || r.declined || r.ignored) {
                val why = when {
                    r.declined -> "하지 않아 멈췄습니다."
                    else -> "멈췄습니다. ${r.spoken}".trim()
                }
                return CommandRecord(
                    command, if (usedAi) CommandRecord.Kind.AGENT else CommandRecord.Kind.FAST,
                    if (r.declined) Status.DONE else Status.ERROR,
                    "‘${shortcut.name}’ ${i + 1}번째 ‘$step’에서 $why", steps, usage, traces, declined = r.declined,
                )
            }
            if (r.spoken.isNotBlank()) said += r.spoken
            if (i < shortcut.steps.lastIndex) device.awaitSettle(long = true)
        }
        return CommandRecord(
            command, if (usedAi) CommandRecord.Kind.AGENT else CommandRecord.Kind.FAST, Status.DONE,
            said.joinToString(" "), steps, usage, traces,
        )
    }

    private fun agentRecord(command: String, loop: AgentLoop?, status: Status, spoken: String, error: String?) =
        CommandRecord(
            command,
            if (loop != null) CommandRecord.Kind.AGENT else CommandRecord.Kind.NONE,
            status, spoken,
            loop?.stepsSoFar ?: 0, loop?.usageSoFar ?: Usage(), loop?.traceSoFar?.toList() ?: emptyList(),
            error = error,
        )

    private suspend fun runFast(command: String, fast: FastCommand, apps: AppIndex): CommandRecord {
        var declined = false
        var label = fast.toString()
        val (ok, spoken) = when (fast) {
            is FastCommand.OpenApp -> {
                user.status("${fast.app.label} 여는 중")
                val r = device.openApp(fast.app)
                r.ok to if (r.ok) "" else "${fast.app.label} 앱을 열지 못했습니다."
            }
            is FastCommand.Press -> {
                val r = device.press(fast.key)
                r.ok to if (r.ok) "" else "${fast.key.label} 키를 누르지 못했습니다."
            }
            is FastCommand.Volume -> {
                val r = device.setVolume(fast.change)
                r.ok to if (r.ok) "" else "볼륨을 바꾸지 못했습니다."
            }
            is FastCommand.Flashlight -> {
                val r = device.setFlashlight(fast.on)
                r.ok to if (r.ok) "" else "손전등을 조작하지 못했습니다."
            }
            is FastCommand.Media -> {
                val r = device.media(fast.action)
                // 잘 됐으면 말하지 않는다(음악을 가리지 않게). 안 됐을 때만 이유를 말한다.
                r.ok to if (r.ok) "" else r.detail.ifEmpty { "${fast.action.label}을(를) 하지 못했습니다." }
            }
            FastCommand.AutoScroll -> {
                val screen = device.snapshot()
                val routine = AutoScroll(device, screen.packageName, Direction.DOWN, scrollSeconds())
                when {
                    screen.blocked -> false to "이 앱은 안전을 위해 조작하지 않습니다."
                    !startRoutine(routine) -> false to "지금은 자동 스크롤을 할 수 없습니다."
                    else -> true to "자동 스크롤을 시작합니다."
                }
            }
            is FastCommand.SetAlarm -> {
                val r = device.setAlarm(fast.hour, fast.minute)
                r.ok to if (r.ok) "${fast.describe()} 알람." else "알람을 맞추지 못했습니다. 시계 앱을 확인해 주세요."
            }
            is FastCommand.SetTimer -> {
                val r = device.setTimer(fast.seconds)
                r.ok to if (r.ok) "${fast.describe()} 타이머." else "타이머를 시작하지 못했습니다. 시계 앱을 확인해 주세요."
            }
            FastCommand.Stop -> true to ""
            is FastCommand.TapLabel -> false to "" // run()에서 따로 처리한다
            is FastCommand.Call -> {
                label = "전화: " + describeParty(fast.to)
                when (val who = resolve(fast.to)) {
                    is Resolved.Fail -> false to who.spoken
                    is Resolved.Person -> {
                        val name = who.name
                        val shown = if (name != null) "$name\n${who.number}" else who.number
                        val request = ConfirmRequest(
                            Category.CALL, "전화 걸기", shown,
                            "${name ?: spellNumber(who.number)}에게 전화할까요?",
                        )
                        if (!user.confirm(request)) {
                            declined = true
                            true to "전화하지 않았습니다."
                        } else {
                            val r = device.call(who.number)
                            when {
                                !r.ok -> false to "전화를 걸지 못했습니다."
                                r.detail == DIALER_ONLY -> true to "전화 화면을 열었습니다. 통화 버튼을 눌러 주세요."
                                else -> true to ""
                            }
                        }
                    }
                }
            }
            is FastCommand.Sms -> {
                label = "문자 작성: " + describeParty(fast.to) + ", 내용 ${fast.body.length}자"
                when (val who = resolve(fast.to)) {
                    is Resolved.Fail -> false to who.spoken
                    is Resolved.Person -> {
                        val r = device.composeSms(who.number, fast.body)
                        if (r.ok) {
                            true to "문자 작성 화면을 열었습니다. 내용을 확인하고 보내기를 눌러 주세요."
                        } else {
                            false to "문자 화면을 열지 못했습니다."
                        }
                    }
                }
            }
            is FastCommand.Navigate -> {
                val map = MapLinks.navigate(fast.place, apps)
                user.status("${map.appLabel}에서 ‘${fast.place}’ 여는 중")
                val r = device.openUri(map.uri, map.packageName)
                when {
                    !r.ok -> false to "지도를 열지 못했습니다."
                    map.routeOpened -> true to ""
                    else -> true to "${map.appLabel}에서 ‘${fast.place}’을(를) 찾았습니다. 길찾기를 눌러 주세요."
                }
            }
            is FastCommand.Search -> {
                val link = MapLinks.search(fast.where, fast.query, apps)
                user.status("${link.appLabel}에서 ‘${fast.query}’ 검색 중")
                val r = device.openUri(link.uri, link.packageName)
                r.ok to if (r.ok) "" else "${fast.where.label} 검색을 열지 못했습니다."
            }
            is FastCommand.OpenSettings -> {
                val r = device.openSettings(fast.page)
                when {
                    !r.ok -> false to "${fast.page.label} 화면을 열지 못했습니다."
                    // 앱이 직접 켜고 끌 수는 없어(안드로이드 제한) 그 설정 화면을 열어 준다.
                    fast.toggle != null -> true to "${fast.page.label} 화면을 열었습니다. 직접 ${fast.toggle} 주세요."
                    else -> true to ""
                }
            }
            is FastCommand.Global -> {
                if (fast.action == GlobalAction.SCREENSHOT && device.snapshot().blocked) {
                    return CommandRecord(command, CommandRecord.Kind.FAST, Status.REFUSED, "이 앱은 안전을 위해 캡처하지 않습니다.", steps = 1)
                }
                val r = device.globalAction(fast.action)
                r.ok to if (r.ok) "" else "${fast.action.label}을(를) 하지 못했습니다."
            }
            is FastCommand.ScrollScreen -> {
                val screen = device.snapshot()
                if (screen.blocked) {
                    false to "이 앱은 안전을 위해 조작하지 않습니다."
                } else {
                    val r = device.glide(fast.direction, SCROLL_PERCENT)
                    r.ok to if (r.ok) "" else "화면을 넘기지 못했습니다."
                }
            }
            is FastCommand.Info -> true to info(fast.kind)
            FastCommand.Help -> true to HELP_TEXT
        }
        return CommandRecord(
            command, CommandRecord.Kind.FAST, if (ok) Status.DONE else Status.ERROR, spoken,
            steps = 1, trace = listOf(TraceStep(label, ok, spoken)), declined = declined,
        )
    }

    private fun info(kind: InfoKind): String {
        val t = now()
        return when (kind) {
            InfoKind.TIME -> {
                val ampm = if (t.hour < 12) "오전" else "오후"
                val h = if (t.hour % 12 == 0) 12 else t.hour % 12
                "$ampm ${h}시${if (t.minute == 0) "" else " ${t.minute}분"}입니다."
            }
            InfoKind.DATE -> "${t.monthValue}월 ${t.dayOfMonth}일 ${t.format(DAY_FORMAT)}입니다."
            InfoKind.BATTERY -> device.battery()?.let { b ->
                "배터리 ${b.percent}퍼센트${if (b.charging) ", 충전 중" else ""}입니다."
            } ?: "배터리 상태를 알 수 없습니다."
        }
    }

    private sealed interface Resolved {
        data class Person(val name: String?, val number: String) : Resolved
        data class Fail(val spoken: String) : Resolved
    }

    /**
     * 받는 사람을 번호로 바꾼다. 연락처는 폰 안에서만 찾고 Claude에게 보내지 않는다.
     * 같은 이름이 여럿이면 한 번 되묻는다.
     */
    private suspend fun resolve(party: Party): Resolved {
        val name = when (party) {
            is Party.Number -> return Resolved.Person(null, party.digits)
            is Party.Name -> party.name
        }
        val found = when (val lookup = device.findContacts(name)) {
            ContactLookup.NoPermission -> return Resolved.Fail(
                "이름으로 전화·문자하려면 Claude가 필요합니다. AI 없이 하려면 ‘010 1234 5678로 전화해’처럼 번호로 말씀해 주세요.",
            )
            is ContactLookup.Found -> ContactPick.narrow(name, lookup.contacts)
        }
        if (found.isEmpty()) return Resolved.Fail("연락처에서 ‘$name’을(를) 찾지 못했습니다.")
        if (found.size == 1) return Resolved.Person(found[0].name, found[0].number)
        val options = found.take(ContactPick.MAX_CHOICES)
        val question = "‘$name’(으)로 찾은 번호가 여럿입니다. " +
            options.mapIndexed { i, c -> "${i + 1}번 ${c.name}${if (c.type.isNotEmpty()) " ${c.type}" else ""}" }.joinToString(", ") +
            " 중 어느 것인가요?"
        val answer = user.ask(question) ?: return Resolved.Fail("답을 듣지 못해 그만두었습니다.")
        val i = ContactPick.choose(answer, options) ?: return Resolved.Fail("어느 분인지 알아듣지 못해 그만두었습니다.")
        return Resolved.Person(options[i].name, options[i].number)
    }

    /**
     * "전송 눌러"처럼 버튼 이름을 말한 명령. Claude를 부르지 않고 바로 누른다(요금 없음).
     * 차단 앱·비밀번호 칸·보내기 같은 민감한 버튼은 Claude가 누를 때와 같은 검사를 거친다.
     * @return 화면에서 그 버튼을 하나로 찾지 못했으면 null(Claude에게 넘긴다).
     */
    private suspend fun tapByLabel(command: String, label: String): CommandRecord? {
        val screen = device.snapshot()
        fun record(ok: Boolean, spoken: String, detail: String = spoken) = CommandRecord(
            command, CommandRecord.Kind.FAST, if (ok) Status.DONE else Status.ERROR, spoken,
            steps = 1, trace = listOf(TraceStep("버튼 누르기: $label", ok, detail)),
        )
        if (screen.blocked) return record(false, "이 앱은 안전을 위해 조작하지 않습니다.")
        var target = screen.findByLabel(label) ?: return null
        when (val verdict = policy.checkTap(target, screen, purpose = null)) {
            is Verdict.Deny -> return record(false, "그 버튼은 안전을 위해 누르지 않습니다.", verdict.message)
            is Verdict.Confirm -> {
                if (!user.confirm(verdict.request)) return record(true, "누르지 않았습니다.").copy(declined = true)
                // 답을 기다리는 동안 화면이 바뀌었으면, 승인받은 바로 그 버튼이 그대로 있을 때만 누른다.
                val now = device.snapshot()
                target = now.takeIf { it.packageName == screen.packageName }?.findSame(target)
                    ?: return record(false, "답을 기다리는 동안 화면이 바뀌어 누르지 않았습니다.")
            }
            Verdict.Allow -> Unit
        }
        val name = target.label.take(20).ifEmpty { label }
        user.status("\"$name\" 누르는 중")
        val r = device.tap(target)
        return if (r.ok) {
            record(true, "", "\"${target.label.take(30)}\" 눌렀습니다.")
        } else {
            record(false, "‘$name’ 버튼을 누르지 못했습니다.", r.detail)
        }
    }

    private companion object {
        /** (완료)만 있으면 빈 답(말없이 넘어감), (완료) 뒤에 덧붙인 말이 있으면 그 말만. */
        fun quietWhenDone(spoken: String): String {
            if (!spoken.contains(SystemPrompt.DONE)) return spoken
            val rest = spoken.replace(SystemPrompt.DONE, "").trim()
            return if (rest.all { it == '.' || it.isWhitespace() }) "" else rest
        }

        /** 화면을 넘길 때 한 번에 움직이는 양(화면 높이의 %). */
        const val SCROLL_PERCENT = 60

        val DAY_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEEE", Locale.KOREAN)

        const val HELP_TEXT = "AI 없이 되는 명령은 앱 열기, 전화와 문자, 길찾기, 검색, 알람과 타이머, 볼륨, 손전등, " +
            "음악 넘기기, 설정 화면, 화면 캡처, 화면 넘기기, 시간과 배터리입니다. " +
            "‘카톡 열고 볼륨 올려’처럼 이어서 말해도 되고, 자주 쓰는 동작은 앱에서 이름을 붙여 등록할 수 있습니다. " +
            "그 밖의 일은 Claude가 화면을 보고 해 드립니다."

        /** 기록에 남길 받는 사람(번호는 가운데를 가린다). */
        fun describeParty(p: Party): String = when (p) {
            is Party.Name -> p.name
            is Party.Number -> maskNumber(p.digits)
        }

        fun maskNumber(digits: String): String =
            if (digits.length <= 4) digits else "*".repeat(digits.length - 4) + digits.takeLast(4)

        /** 번호를 한 자리씩 띄어 읽게 한다. */
        fun spellNumber(digits: String): String = digits.toList().joinToString(" ")

        /** 앱이나 화면을 새로 여는 명령(다음 명령 전에 더 오래 기다린다). */
        fun FastCommand.opensScreen(): Boolean = this is FastCommand.OpenApp || this is FastCommand.Navigate ||
            this is FastCommand.Search || this is FastCommand.OpenSettings || this is FastCommand.Call || this is FastCommand.Sms

        /** Claude에게 함께 알려 주는 다른 후보 수. */
        const val MAX_HEARD_ALSO = 3
        val NOW_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy년 M월 d일 EEEE a h시 m분", Locale.KOREAN)
    }
}
