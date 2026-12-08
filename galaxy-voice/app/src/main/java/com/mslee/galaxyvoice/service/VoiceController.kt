package com.mslee.galaxyvoice.service

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import com.mslee.galaxyvoice.agent.ClaudeLlmClient
import com.mslee.galaxyvoice.core.action.Key
import com.mslee.galaxyvoice.core.agent.CommandRecord
import com.mslee.galaxyvoice.core.agent.CommandRunner
import com.mslee.galaxyvoice.core.agent.Exchange
import com.mslee.galaxyvoice.core.agent.FastCommands
import com.mslee.galaxyvoice.core.agent.LlmClient
import com.mslee.galaxyvoice.core.agent.Status
import com.mslee.galaxyvoice.core.agent.UserChannel
import com.mslee.galaxyvoice.core.safety.ConfirmRequest
import com.mslee.galaxyvoice.core.safety.SafetyPolicy
import com.mslee.galaxyvoice.core.safety.YesNo
import com.mslee.galaxyvoice.data.AppSettings
import com.mslee.galaxyvoice.data.CommandLog
import com.mslee.galaxyvoice.data.LogEntry
import com.mslee.galaxyvoice.data.MicPath
import com.mslee.galaxyvoice.data.SecureStore
import com.mslee.galaxyvoice.service.OverlayController.BubbleState
import com.mslee.galaxyvoice.ui.SetupActivity
import com.mslee.galaxyvoice.voice.ListenActivity
import com.mslee.galaxyvoice.voice.ListenBroker
import com.mslee.galaxyvoice.voice.SpeechInput
import com.mslee.galaxyvoice.voice.SpeechInput.Reason
import com.mslee.galaxyvoice.voice.SpeechInput.Result
import com.mslee.galaxyvoice.voice.SpeechOutput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 음성 대화의 흐름을 묶는다: 듣기 → 실행 → (필요하면 확인 질문) → 결과 말하기 → 이어서 듣기.
 * 한 번 부르면 조용해지거나 "그만"이라고 할 때까지 버튼 없이 계속 말로 시킬 수 있다.
 * 한 번에 한 건만 처리하고, 떠 있는 버튼을 다시 누르면 언제든 멈춘다.
 */
class VoiceController(
    private val service: VoiceAccessibilityService,
    private val settings: AppSettings,
) : UserChannel {
    // 예상하지 못한 오류가 접근성 서비스 전체를 죽이지 않게 마지막에 받아 둔다.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, e -> Log.e(TAG, "처리하지 못한 오류", e) },
    )
    private val secure = SecureStore(service)
    private val log = CommandLog(service)
    private val speechIn = SpeechInput(service, settings)
    private val speechOut = SpeechOutput(service)
    private val overlay get() = service.overlay
    private val device get() = service.device

    private var job: Job? = null
    private var command = ""
    private var llm: Triple<String, String, ClaudeLlmClient>? = null

    /** 멈추라고 한 뒤 화면을 정리하는 동안에도 '일하는 중'으로 본다(연달아 두 번 눌러도 다시 듣기 시작하지 않게). */
    val busy: Boolean get() = job?.isCompleted == false

    // ── 바깥에서 부르는 것 ─────────────────────────────────────

    /** 떠 있는 버튼·빠른 설정 타일·홈 길게 누르기: 쉬고 있으면 듣기 시작, 일하는 중이면 정지. */
    fun toggle() {
        if (busy) stop() else startVoice()
    }

    fun startVoice() = start { session(null) }

    /** 빠른 설정 타일에서 부를 때: 알림창을 먼저 닫는다. */
    fun startFromShade() = start {
        closeShade()
        delay(450)
        session(null)
    }

    /** 앱 화면에서 글자로 입력한 명령. */
    fun runTyped(text: String) = start { session(text) }

    fun stop() {
        job?.cancel()
        speechOut.stop()
    }

    fun shutdown() {
        stop()
        scope.cancel()
        speechOut.shutdown()
    }

    private fun start(block: suspend () -> Unit) {
        val previous = job
        job = scope.launch {
            // 앞의 일이 화면 정리까지 끝낸 뒤에 시작한다. 기다리는 동안 이 일이 취소되어도 끝까지 기다려야
            // 그다음 일이 앞의 일의 정리와 겹치지 않는다.
            withContext(NonCancellable) { previous?.cancelAndJoin() }
            ensureActive()
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "명령 처리 중 오류", e)
                recordCrash(e)
                withContext(NonCancellable) {
                    overlay.showStatus("문제가 생겼습니다", "갤럭시 앱의 최근 명령에서 기록을 공유해 주세요")
                    delay(2500)
                }
            } finally {
                command = ""
                overlay.hideConfirm()
                overlay.hideStatus()
                overlay.setBubbleState(BubbleState.IDLE)
            }
        }
    }

    // ── 대화 한 번(명령 한 건 또는 이어지는 여러 건) ─────────────

    private suspend fun session(typed: String?) {
        if (locked()) {
            // 잠금 화면에서는 화면을 읽지도 조작하지도 않는다.
            say("잠금을 푼 뒤에 다시 불러 주세요.")
            return
        }
        var text = if (typed != null) {
            overlay.setBubbleState(BubbleState.WORKING)
            overlay.showStatus("준비하는 중", typed)
            typed
        } else {
            when (val heard = listen("말씀하세요", probe = true)) {
                is Result.Heard -> heard.text
                is Result.Failed -> {
                    reportListenFailure(heard)
                    return
                }
            }
        }
        val history = ArrayDeque<Exchange>()
        var turns = 0
        while (true) {
            if (typed == null && FastCommands.isClosing(text)) {
                overlay.showStatus("갤럭시", "네, 여기까지 하겠습니다")
                delay(700)
                return
            }
            command = text
            overlay.setBubbleState(BubbleState.WORKING)
            overlay.showStatus("처리하는 중", text)
            // 이 앱의 화면은 조작 대상이 아니므로, 먼저 홈으로 나가 조작할 화면을 만든다.
            if (device.foregroundIsOwnApp()) {
                device.press(Key.HOME)
                device.awaitSettle(long = true)
            }
            val record = newRunner().run(text, history.toList())
            if (record.spoken.isBlank()) delay(300) else say(record.spoken)

            // 글자로 시킨 명령은 한 건으로 끝낸다. 말로 시작했으면 버튼을 다시 누르지 않아도 이어서 듣는다.
            if (typed != null || !settings.followUp) return
            // 오류로 끝났으면 이어 듣지 않는다. 주변 소리를 명령으로 알아듣고 같은 오류를 되풀이하지 않게 한다.
            if (record.status == Status.ERROR) return
            if (++turns >= MAX_TURNS) {
                overlay.showStatus("갤럭시", "대화가 길어져 여기서 마칩니다. 더 시키려면 버튼을 눌러 주세요")
                delay(2000)
                return
            }
            if (locked()) return
            history.addLast(Exchange(record.command, record.spoken))
            while (history.size > HISTORY_TURNS) history.removeFirst()
            command = ""
            // 조용하면(더 시킬 일이 없으면) 그대로 끝낸다.
            val next = listen("이어서 말씀하세요", hint = "듣는 중… 끝내려면 ‘그만’") as? Result.Heard ?: return
            text = next.text
        }
    }

    private fun locked(): Boolean = try {
        service.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
    } catch (e: Exception) {
        false
    }

    private fun newRunner() = CommandRunner(
        device = device,
        user = this,
        policy = SafetyPolicy(settings.blockedApps()),
        llm = ::llmClient,
        config = settings::agentConfig,
        onRecord = { record ->
            save(LogEntry(record, settings.model))
            device.warmUp()
        },
    )

    /** 기록은 부가 기능이다. 저장 공간이 없어 쓰지 못해도 명령 처리에는 영향을 주지 않는다. */
    private fun save(entry: LogEntry) {
        scope.launch(Dispatchers.IO) {
            try {
                log.add(entry)
            } catch (e: Exception) {
                Log.w(TAG, "기록을 저장하지 못함", e)
            }
        }
    }

    /** 예상하지 못한 오류는 원인을 찾을 수 있게 기록에 남긴다(사용자가 공유해 줄 수 있다). */
    private fun recordCrash(e: Exception) {
        val record = CommandRecord(
            command = command.ifBlank { "(명령 없음)" },
            kind = CommandRecord.Kind.NONE,
            status = Status.ERROR,
            spoken = "",
            startedAtMillis = System.currentTimeMillis(),
            error = e.stackTraceToString().take(CRASH_TEXT),
        )
        save(LogEntry(record, settings.model))
    }

    private fun llmClient(): LlmClient? {
        val key = secure.apiKey() ?: return null
        val model = settings.model
        llm?.let { (k, m, client) -> if (k == key && m == model) return client }
        return ClaudeLlmClient(key, model).also { llm = Triple(key, model, it) }
    }

    /** 화면 위에 글로 보여 주고, 설정이 켜져 있으면 소리 내어 읽는다. */
    private suspend fun say(text: String) {
        overlay.showStatus("갤럭시", text)
        val spoken = settings.speak && speechOut.speak(text)
        // 소리로 읽지 못했으면 읽을 시간만큼 글자를 띄워 둔다.
        delay(if (spoken) 350 else (1500L + text.length * 70L).coerceAtMost(7000L))
    }

    private suspend fun reportListenFailure(failure: Result.Failed) {
        when (failure.reason) {
            Reason.NO_SPEECH -> {
                overlay.showStatus("듣지 못했습니다", "버튼을 누르고 다시 말씀해 주세요")
                delay(1300)
            }
            Reason.NO_PERMISSION -> {
                say("마이크를 쓸 수 없습니다. 갤럭시 앱의 설치 점검에서 마이크 권한과 마이크 시험을 확인해 주세요.")
                openSetup(null)
            }
            Reason.NETWORK -> say("음성 인식에 인터넷 연결이 필요합니다.")
            Reason.UNAVAILABLE -> say("이 폰의 음성 인식을 쓸 수 없습니다. 갤럭시 앱의 설치 점검에서 마이크 시험을 해 주세요.")
            Reason.BUSY, Reason.ERROR -> say("음성 인식에 문제가 생겼습니다. 다시 눌러 주세요.")
        }
    }

    // ── 듣기 ───────────────────────────────────────────────────

    /**
     * 한 번 듣는다. '자동'에서는 서비스에서 바로 듣고, 그게 이 폰에서 막혀 있으면 듣기 화면으로 바꾼다.
     * 백그라운드 마이크가 막힌 폰은 오류 대신 무음만 주기도 해서, 연달아 아무것도 못 들으면 듣기 화면을 써 본다.
     *
     * @param probe 못 들었을 때 듣기 화면으로 바꿔 볼지. 사용자가 방금 버튼을 눌러 말하려는 것이 분명한
     *   첫 듣기에서만 켠다. 확인 질문이나 이어 듣기에서는 말없이 넘어가는 것이 정상이라 켜지 않는다.
     */
    private suspend fun listen(title: String, probe: Boolean = false, hint: String = "듣는 중…"): Result {
        if (service.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return Result.Failed(Reason.NO_PERMISSION, via = "권한 없음")
        }
        overlay.setBubbleState(BubbleState.LISTENING)
        overlay.showStatus(title, hint)
        // 듣기가 끝난 뒤 늦게 도착한 중간 결과가 닫힌 상태창을 다시 띄우지 않게 한다.
        var live = true
        val onPartial = { text: String -> if (live) overlay.showStatus(title, text) }
        try {
            val path = settings.micPath
            if (path == MicPath.ACTIVITY || (path == MicPath.AUTO && settings.directMicFailed)) {
                return listenViaActivity(onPartial)
            }
            val direct = speechIn.listen(onPartial)
            if (direct is Result.Heard) {
                if (settings.directSilentCount != 0) settings.directSilentCount = 0
                if (settings.directFailEvidence != 0) settings.directFailEvidence = 0
                return direct
            }
            if (path == MicPath.DIRECT || !probe) return direct
            val failure = direct as Result.Failed
            val suspicious = when (failure.reason) {
                Reason.NO_SPEECH -> {
                    settings.directSilentCount += 1
                    settings.directSilentCount >= SILENT_TRIES
                }
                Reason.NO_PERMISSION, Reason.ERROR -> true
                else -> false
            }
            if (!suspicious) return direct
            overlay.showStatus(title, "다시 한 번 말씀해 주세요…")
            val viaActivity = listenViaActivity(onPartial)
            if (viaActivity is Result.Heard) {
                // 말을 늦게 시작했거나 인식기가 한 번 삐끗한 것일 수 있으니, 같은 일이 거듭될 때만
                // '이 폰은 듣기 화면으로만 들린다'고 정한다.
                val evidence = settings.directFailEvidence + 1
                settings.directFailEvidence = evidence
                if (evidence >= FAIL_EVIDENCE) settings.directMicFailed = true
            } else if (failure.reason == Reason.NO_SPEECH) {
                settings.directSilentCount = 0 // 둘 다 조용했으면 그냥 말을 안 한 것
            }
            return viaActivity
        } finally {
            live = false
            overlay.setBubbleState(BubbleState.WORKING)
        }
    }

    private suspend fun listenViaActivity(onPartial: (String) -> Unit): Result {
        val request = ListenBroker.Request(onPartial)
        ListenBroker.post(request)
        try {
            service.startActivity(
                Intent(service, ListenActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
            )
            return withTimeoutOrNull(ACTIVITY_LISTEN_MS) { request.result.await() }
                ?: Result.Failed(Reason.ERROR, via = "듣기 화면이 응답하지 않음")
        } catch (e: RuntimeException) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            return Result.Failed(Reason.ERROR, via = "듣기 화면을 열지 못함")
        } finally {
            ListenBroker.cancel()
            // 듣기 화면이 닫히고 원래 앱이 다시 앞에 올 때까지 기다린다.
            withContext(NonCancellable) { device.awaitOtherApp() }
        }
    }

    // ── 에이전트가 사용자와 주고받는 창구 ──────────────────────

    override fun status(text: String) {
        overlay.showStatus(text, command.ifBlank { null })
    }

    /** 화면의 버튼과 음성 답 가운데 먼저 온 쪽을 따른다. 시간 안에 답이 없으면 하지 않는다. */
    override suspend fun confirm(request: ConfirmRequest): Boolean {
        val answer = CompletableDeferred<Boolean>()
        overlay.showConfirm(request) { answer.complete(it) }
        try {
            return withTimeoutOrNull(CONFIRM_MS) {
                coroutineScope {
                    val voice = launch {
                        if (settings.speak) speechOut.speak(request.spoken)
                        repeat(2) { attempt ->
                            val heard = listen("확인: ‘응’ 또는 ‘아니’")
                            val decided = (heard as? Result.Heard)?.let { YesNo.parse(it.text) }
                            if (decided != null) {
                                answer.complete(decided)
                                return@launch
                            }
                            if (attempt == 0 && heard is Result.Heard && settings.speak) {
                                speechOut.speak("네 또는 아니오로 말씀해 주세요.")
                            }
                        }
                        overlay.showStatus("확인을 기다리는 중", "아래 버튼을 눌러 주세요")
                    }
                    val decided = answer.await()
                    voice.cancelAndJoin()
                    decided
                }
            } ?: false
        } finally {
            speechOut.stop()
            overlay.hideConfirm()
            overlay.showStatus("처리하는 중", command.ifBlank { null })
        }
    }

    override suspend fun ask(question: String): String? {
        overlay.showStatus("갤럭시", question)
        if (settings.speak) speechOut.speak(question)
        val heard = listen(question)
        overlay.showStatus("처리하는 중", command.ifBlank { null })
        return (heard as? Result.Heard)?.text
    }

    // ── 설치 점검의 시험 ───────────────────────────────────────

    /** 홈 화면으로 나가서(= 다른 앱이 앞에 있는 상태) 마이크가 열리는지 본다. 결과에 맞춰 듣는 방식을 정한다. */
    fun testMic() = start {
        val report = StringBuilder("[마이크 시험]\n")
        try {
            report.append("음성 인식 서비스: ").append(speechIn.describeServices()).append('\n')
            if (service.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                report.append("마이크 권한이 없습니다. 위의 ‘마이크 권한’부터 허용해 주세요.\n")
                return@start
            }
            device.press(Key.HOME)
            device.awaitSettle(long = true)
            overlay.setBubbleState(BubbleState.LISTENING)
            val first = "마이크 시험 1/2"
            overlay.showStatus(first, "‘안녕하세요’라고 말해 보세요")
            val direct = speechIn.listen { overlay.showStatus(first, it) }
            report.append("바로 듣기: ").append(SpeechInput.describe(direct)).append('\n')
            if (direct is Result.Heard) {
                settings.directMicFailed = false
                settings.directSilentCount = 0
                settings.directFailEvidence = 0
                report.append("→ 다른 앱 위에서도 바로 들립니다. 듣기 화면은 필요 없습니다.\n")
            } else {
                val second = "마이크 시험 2/2"
                overlay.showStatus(second, "한 번 더 ‘안녕하세요’라고 말해 보세요")
                val viaActivity = listenViaActivity { overlay.showStatus(second, it) }
                report.append("듣기 화면: ").append(SpeechInput.describe(viaActivity)).append('\n')
                if (viaActivity is Result.Heard) {
                    settings.directMicFailed = true
                    report.append("→ 이 폰에서는 듣기 화면 방식으로 듣겠습니다(자동으로 설정됨).\n")
                } else {
                    report.append("→ 두 방식 모두 듣지 못했습니다. 조용한 곳에서 다시 해 보시고, 계속 안 되면 이 결과를 보내 주세요.\n")
                }
            }
            val tts = speechOut.available
            report.append("음성 응답(TTS): ").append(
                when (tts) {
                    true -> "한국어 사용 가능"
                    false -> "한국어 음성을 쓸 수 없음 — 응답은 화면 글자로만 보입니다"
                    null -> "준비 중"
                },
            ).append('\n')
        } finally {
            withContext(NonCancellable) { openSetup(report.toString()) }
        }
    }

    /** 홈 화면을 읽어 본다. 접근성 서비스가 화면 내용을 실제로 받는지 확인하는 시험. */
    fun testScreen() = start {
        val report = StringBuilder("[화면 읽기 시험]\n")
        try {
            overlay.setBubbleState(BubbleState.WORKING)
            overlay.showStatus("화면 읽기 시험", "홈 화면을 읽는 중")
            device.press(Key.HOME)
            device.awaitSettle(long = true)
            val started = System.currentTimeMillis()
            val screen = device.snapshot()
            val took = System.currentTimeMillis() - started
            report.append("요소 ").append(screen.elements.size).append("개, ").append(took).append("ms\n")
            report.append("설치된 앱 ").append(device.installedApps().size).append("개 인식\n\n")
            val lines = screen.render().lines()
            report.append(lines.take(SCREEN_TEST_LINES).joinToString("\n"))
            if (lines.size > SCREEN_TEST_LINES) report.append("\n… (").append(lines.size - SCREEN_TEST_LINES).append("줄 더 있음)")
            report.append('\n')
        } finally {
            withContext(NonCancellable) { openSetup(report.toString()) }
        }
    }

    private fun openSetup(report: String?) {
        if (report != null) SetupActivity.pendingReport = report
        try {
            service.startActivity(
                Intent(service, SetupActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        } catch (e: Exception) {
            // 화면을 못 열어도 결과는 다음에 앱을 열 때 보인다
        }
    }

    /** 빠른 설정 타일을 누르면 알림창이 펼쳐진 채이므로 닫는다. 안드로이드 11에는 전용 동작이 없어 뒤로 키를 쓴다. */
    private fun closeShade() {
        val action = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE
        } else {
            AccessibilityService.GLOBAL_ACTION_BACK
        }
        service.performGlobalAction(action)
    }

    private companion object {
        const val TAG = "GalaxyVoice"
        const val SILENT_TRIES = 2

        /** '바로 듣기 실패 → 듣기 화면 성공'이 이만큼 거듭되면 듣기 화면 방식으로 굳힌다. */
        const val FAIL_EVIDENCE = 2

        /** 한 번 부른 뒤 버튼 없이 이어서 시킬 수 있는 명령 수. 주변 소리에 끝없이 반응하지 않게 한다. */
        const val MAX_TURNS = 10
        const val CRASH_TEXT = 4000

        /** 이어지는 대화에서 Claude에게 함께 알려 주는 앞선 대화의 수. */
        const val HISTORY_TURNS = 3
        const val ACTIVITY_LISTEN_MS = 25_000L
        const val CONFIRM_MS = 45_000L
        const val SCREEN_TEST_LINES = 25
    }
}
