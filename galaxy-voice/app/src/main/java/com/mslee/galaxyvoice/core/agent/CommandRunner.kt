package com.mslee.galaxyvoice.core.agent

import com.mslee.galaxyvoice.core.action.AppIndex
import com.mslee.galaxyvoice.core.action.Device
import com.mslee.galaxyvoice.core.action.Direction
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
) {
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
        var loop: AgentLoop? = null
        var pickedNote: TraceStep? = null
        var mediaNote: TraceStep? = null
        fun finish(record: CommandRecord): CommandRecord =
            record.copy(
                startedAtMillis = startedAt,
                durationMillis = nowMillis() - startedAt,
                trace = listOfNotNull(pickedNote, mediaNote) + record.trace,
            ).also(onRecord)

        try {
            if (command.isBlank()) {
                return finish(CommandRecord(rawCommand, CommandRecord.Kind.NONE, Status.DONE, "네, 말씀하세요."))
            }
            val apps = AppIndex(device.installedApps())
            if (alternatives.isNotEmpty()) {
                val picked = FastCommands.stripWakeName(
                    CommandPicker.pick(listOf(rawCommand) + alternatives, apps, now()) { device.snapshot() },
                )
                if (picked.isNotBlank() && picked != command) {
                    pickedNote = TraceStep("음성 후보", true, "\"$command\" 대신 \"$picked\"(앱·버튼 이름이 맞는 후보)")
                    command = picked
                }
            }
            val heardAlso = (listOf(FastCommands.stripWakeName(rawCommand)) + alternatives.map(FastCommands::stripWakeName))
                .filter { it.isNotBlank() && it != command }
                .distinct()
                .take(MAX_HEARD_ALSO)
            when (val fast = FastCommands.parse(command, apps, now())) {
                null -> Unit
                // 화면에서 그 글자의 버튼을 딱 하나 찾았을 때만 바로 누른다. 못 찾으면 Claude가 화면을 보고 판단한다.
                is FastCommand.TapLabel -> tapByLabel(command, fast.label)?.let { return finish(it) }
                // 미디어 키가 먹지 않으면(받을 음악 앱이 없음) Claude가 화면을 보고 직접 틀거나 넘긴다.
                is FastCommand.Media -> {
                    val record = runFast(command, fast)
                    if (record.status == Status.DONE || llm() == null) return finish(record)
                    mediaNote = TraceStep("미디어 키 ${fast.action.label}", false, record.spoken + " → Claude에게 넘김")
                }
                else -> return finish(runFast(command, fast))
            }
            val client = llm() ?: return finish(
                CommandRecord(
                    command, CommandRecord.Kind.AGENT, Status.ERROR,
                    "이 명령은 Claude가 필요한데 API 키가 아직 없습니다. 갤럭시 앱의 설정에서 키를 입력해 주세요.",
                ),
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
            return finish(
                CommandRecord(
                    command, CommandRecord.Kind.AGENT, out.status, spoken,
                    out.steps, out.usage, out.trace, ignored = ignored,
                ),
            )
        } catch (e: CancellationException) {
            finish(agentRecord(command, loop, Status.CANCELLED, "", null))
            throw e
        } catch (e: LlmException) {
            return finish(agentRecord(command, loop, Status.ERROR, e.spoken(), "${e.kind}: ${e.message}"))
        } catch (e: Exception) {
            return finish(
                agentRecord(command, loop, Status.ERROR, "처리하는 중에 문제가 생겼습니다. 기록을 공유해 주시면 살펴보겠습니다.", e.toString()),
            )
        }
    }

    private fun agentRecord(command: String, loop: AgentLoop?, status: Status, spoken: String, error: String?) =
        CommandRecord(
            command,
            if (loop != null) CommandRecord.Kind.AGENT else CommandRecord.Kind.NONE,
            status, spoken,
            loop?.stepsSoFar ?: 0, loop?.usageSoFar ?: Usage(), loop?.traceSoFar?.toList() ?: emptyList(),
            error = error,
        )

    private suspend fun runFast(command: String, fast: FastCommand): CommandRecord {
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
        }
        return CommandRecord(
            command, CommandRecord.Kind.FAST, if (ok) Status.DONE else Status.ERROR, spoken,
            steps = 1, trace = listOf(TraceStep(fast.toString(), ok, spoken)),
        )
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
                if (!user.confirm(verdict.request)) return record(true, "누르지 않았습니다.")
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

        /** Claude에게 함께 알려 주는 다른 후보 수. */
        const val MAX_HEARD_ALSO = 3
        val NOW_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy년 M월 d일 EEEE a h시 m분", Locale.KOREAN)
    }
}
