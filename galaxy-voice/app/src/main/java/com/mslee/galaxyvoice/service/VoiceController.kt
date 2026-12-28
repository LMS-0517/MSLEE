package com.mslee.galaxyvoice.service

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.mslee.galaxyvoice.agent.ClaudeLlmClient
import com.mslee.galaxyvoice.core.action.AppIndex
import com.mslee.galaxyvoice.core.action.Key
import com.mslee.galaxyvoice.core.action.MediaAction
import com.mslee.galaxyvoice.core.agent.AutoPlay
import com.mslee.galaxyvoice.core.agent.AutoScroll
import com.mslee.galaxyvoice.core.agent.Routine
import com.mslee.galaxyvoice.core.agent.CommandRecord
import com.mslee.galaxyvoice.core.agent.CommandRunner
import com.mslee.galaxyvoice.core.agent.Exchange
import com.mslee.galaxyvoice.core.agent.FastCommands
import com.mslee.galaxyvoice.core.agent.LlmClient
import com.mslee.galaxyvoice.core.agent.Status
import com.mslee.galaxyvoice.core.agent.TraceStep
import com.mslee.galaxyvoice.core.agent.UserChannel
import com.mslee.galaxyvoice.core.safety.ConfirmRequest
import com.mslee.galaxyvoice.core.safety.SafetyPolicy
import com.mslee.galaxyvoice.core.safety.YesNo
import com.mslee.galaxyvoice.core.screen.Role
import com.mslee.galaxyvoice.core.voice.Corrections
import com.mslee.galaxyvoice.core.voice.Echo
import com.mslee.galaxyvoice.core.voice.Utterance
import com.mslee.galaxyvoice.core.voice.WakeDetector
import com.mslee.galaxyvoice.data.AppSettings
import com.mslee.galaxyvoice.core.agent.TrackedLlmClient
import com.mslee.galaxyvoice.data.ConnectionStatus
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
import com.mslee.galaxyvoice.voice.Tuning
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDateTime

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
    private val speechOut = SpeechOutput(service) { Tuning(settings.ttsRate, settings.ttsPitch, settings.ttsVoice) }
    private var tone: ToneGenerator? = null

    /** 내 단어장(대화 한 번 동안 같은 것을 쓴다). */
    private var corrections = Corrections(emptyList())

    /** 인식기에 미리 알려 줄 말: 내 단어장, 앱 이름, 지금 화면의 짧은 버튼 이름, 자주 쓰는 명령어. */
    private var hints: List<String> = emptyList()
    private val overlay get() = service.overlay
    private val device get() = service.device

    private var job: Job? = null
    private val main = Handler(Looper.getMainLooper())

    /** 뒤에서 도는 일(연속 재생·자동 스크롤). 대화하는 동안에는 멈춰 두고, 대화가 끝나면 이어서 한다. */
    private var routine: Routine? = null
    private var routineJob: Job? = null
    private var command = ""
    private var llm: Triple<String, String, LlmClient>? = null
    private val connection = ConnectionStatus(service)

    /** 이번 명령을 듣고 확인받는 동안 일어난 일(들은 말, 메아리로 버린 말, 실패 이유). 명령 기록에 함께 남긴다. */
    private val notes = ArrayList<String>()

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

    /** "갤럭시"라고 불러서 깨어났을 때. 대화 중이면 무시한다. */
    fun startFromWake(wake: WakeDetector.Wake) {
        if (busy) return
        start { session(null, wake) }
    }

    /** 앱 화면에서 글자로 입력한 명령. */
    fun runTyped(text: String) = start { session(text) }

    fun stop() {
        job?.cancel()
        speechOut.stop()
    }

    fun shutdown() {
        routine = null
        routineJob?.cancel()
        stop()
        scope.cancel()
        speechOut.shutdown()
        tone?.release()
        tone = null
    }

    private fun start(block: suspend () -> Unit) {
        val previous = job
        val mine = scope.launch(start = CoroutineStart.LAZY) {
            // 앞의 일이 화면 정리까지 끝낸 뒤에 시작한다. 기다리는 동안 이 일이 취소되어도 끝까지 기다려야
            // 그다음 일이 앞의 일의 정리와 겹치지 않는다.
            withContext(NonCancellable) {
                previous?.cancelAndJoin()
                // 뒤에서 도는 일은 대화하는 동안 멈춰 둔다(마이크가 열리면 음악이 멈추고, 화면도 함께 쓰기 때문).
                routineJob?.cancelAndJoin()
            }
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
                resumeRoutine()
            }
        }
        job = mine
        // 대화하는 동안에는 호출어 듣기가 마이크를 놓고, 대화가 끝나면 다시 듣는다.
        service.wake?.refresh()
        mine.invokeOnCompletion { main.post { service.wake?.refresh() } }
        mine.start()
    }

    /** 맡아 둔 일이 있으면 뒤에서 (다시) 돌린다. 끝나면 까닭을 잠깐 보여 준다. */
    private fun resumeRoutine() {
        val r = routine ?: return
        if (!scope.isActive) return
        routineJob = scope.launch {
            overlay.keepAwake(true)
            try {
                val why = r.run { now ->
                    overlay.showStatus(now.title, "${now.progress} · 멈추려면 버튼을 누르고 ‘그만’")
                    launch {
                        delay(ROUTINE_STATUS_MS)
                        overlay.hideStatus()
                    }
                }
                routine = null
                overlay.showStatus(r.title, why)
                delay(ROUTINE_END_MS)
                overlay.hideStatus()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "뒤에서 돌던 일이 오류로 끝남", e)
                routine = null
            } finally {
                overlay.keepAwake(false)
            }
        }
    }

    /**
     * 뒤에서 도는 일이 있을 때 들은 말이 그 일을 다루는 말이면("그만", "더 빠르게") 여기서 처리한다.
     * @return 처리했으면 true.
     */
    private suspend fun controlRoutine(text: String): Boolean {
        val r = routine ?: return false
        when (Routine.control(text) ?: return false) {
            Routine.Control.STOP -> {
                routine = null
                if (r is AutoPlay) device.media(MediaAction.PAUSE)
                say("${r.title}을 멈췄습니다.")
            }
            Routine.Control.FASTER, Routine.Control.SLOWER -> {
                val changed = r.pace(Routine.control(text) == Routine.Control.FASTER) ?: return false
                (r as? AutoScroll)?.let { settings.scrollSeconds = it.seconds }
                say(changed)
            }
        }
        return true
    }

    // ── 대화 한 번(명령 한 건 또는 이어지는 여러 건) ─────────────

    /**
     * @param typed 앱 화면에서 글자로 넣은 명령
     * @param wake "갤럭시"라고 불러서 시작했을 때 들은 것. 뒤에 이어 말한 명령이 있으면 다시 묻지 않고 그 말로 시작한다.
     */
    private suspend fun session(typed: String?, wake: WakeDetector.Wake? = null) {
        if (locked()) {
            // 잠금 화면에서는 화면을 읽지도 조작하지도 않는다.
            say("잠금을 푼 뒤에 다시 불러 주세요.")
            return
        }
        corrections = Corrections(settings.dictionary)
        // 부르기 전에 음악이 나오고 있었는지(듣는 동안에는 음악 앱이 잠깐 멈춘다).
        var musicBefore = device.audioPlaying() == true
        var alternatives: List<String> = emptyList()
        // 호출어 뒤에 이어 말한 명령은 폰 안의 작은 인식기가 받아 적은 것이라 틀린 글자가 있을 수 있다.
        var byWake = false
        var text = if (typed != null) {
            overlay.setBubbleState(BubbleState.WORKING)
            overlay.showStatus("준비하는 중", typed)
            typed
        } else if (wake != null && wake.rest.isNotBlank()) {
            if (settings.listenTone) beep()
            overlay.setBubbleState(BubbleState.WORKING)
            note("호출어로 깨어남: \"${wake.text}\"")
            byWake = true
            corrections.apply(wake.rest)
        } else {
            if (wake != null) note("호출어로 깨어남: \"${wake.text}\"")
            refreshHints()
            // 부른 것이 아닌데 잘못 깨어났을 수도 있다. 그때 조용하면 안내 없이 물러난다.
            var first = listen("말씀하세요", probe = wake == null, tone = true)
            // '종료'라고 할 때까지 계속 듣기가 켜져 있으면, 버튼으로 불렀든 호출어로 불렀든 말할 때까지 기다린다.
            // 다만 음악이나 연속 재생 중이면 기다리지 않는다. 마이크가 열려 있는 동안 음악이 멈춰 끊겨 들리기 때문이다.
            if (first is Result.Failed && yieldsToMusic(musicBefore)) {
                if (first.reason == Reason.NO_SPEECH) {
                    overlay.showStatus("갤럭시", if (routine != null) "말씀이 없어 연속 재생을 이어 갑니다" else "말씀이 없어 듣기를 마칩니다")
                    delay(900)
                    return
                }
            } else if (first is Result.Failed && settings.untilClosed && settings.followUp) {
                first = keepWaiting(first, "말씀하세요", "듣는 중… 끝내려면 ‘종료’") ?: return
            }
            when (val heard = first) {
                is Result.Heard -> polish(heard, "말씀하세요").also { alternatives = it.alternatives }.text
                is Result.Failed -> {
                    if (wake != null && heard.reason == Reason.NO_SPEECH) {
                        notes.clear()
                        overlay.showStatus("갤럭시", "부르신 뒤 말씀이 없어 듣기를 마칩니다")
                        delay(1000)
                    } else {
                        reportListenFailure(heard)
                    }
                    return
                }
            }
        }
        val history = ArrayDeque<Exchange>()
        var turns = 0
        while (true) {
            if (controlRoutine(text)) return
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
            val routineBefore = routine
            val record = newRunner().run(text, history.toList(), alternatives, soundWas = musicBefore, byWake = byWake)
            byWake = false
            if (routine != null && routine !== routineBefore) {
                // 방금 연속 재생·자동 스크롤을 맡았다. 결과만 알리고 대화를 마쳐야 그 일이 시작된다.
                if (record.spoken.isBlank()) quietDone(record) else say(record.spoken)
                return
            }

            // 글자로 시킨 명령은 한 건으로 끝낸다. 말로 시작했으면 버튼을 다시 누르지 않아도 이어서 듣는다.
            // '종료'라고 할 때까지 계속 듣기(keep)가 켜져 있으면 조용해도, 오류가 나도, 대화가 길어져도 끝내지 않는다.
            // 꺼져 있으면 오류로 끝났을 때 이어 듣지 않는다(주변 소리를 명령으로 알아듣고 같은 오류를 되풀이하지 않게).
            val keep = typed == null && settings.followUp && settings.untilClosed && !yieldsToMusic(musicBefore)
            if (record.ignored && !keep) {
                // 비서에게 한 말이 아니었다(혼잣말·주변 소리). 대꾸하지 않고 조용히 마친다.
                overlay.showStatus("갤럭시", "저에게 하신 말씀이 아닌 것 같아 듣기를 마칩니다")
                delay(1200)
                return
            }
            val continuing = typed == null && settings.followUp && (keep || record.status != Status.ERROR)
            // 음악·영상이 나오는 중에 계속 들으면 그동안 소리가 멈춘다. 그때는 결과만 알리고 마친다.
            val nowPlaying = continuing && playing(musicBefore)
            // 연속 재생은 대화하는 동안 잠깐 멈춰 있다. 명령 한 건을 했으면 대화를 마쳐 다시 이어 가게 한다.
            val music = continuing && (nowPlaying || routine != null) && !settings.followUpOverMusic
            musicBefore = nowPlaying
            if (!continuing || music || (!keep && ++turns >= MAX_TURNS) || locked()) {
                if (record.spoken.isBlank()) quietDone(record) else say(record.spoken)
                if (music) {
                    overlay.showStatus(
                        "갤럭시",
                        if (routine != null) "연속 재생을 이어 갑니다. 더 시키려면 버튼을 눌러 주세요"
                        else "음악이 나오는 동안은 듣기를 마칩니다. 더 시키려면 버튼을 눌러 주세요",
                    )
                    delay(1500)
                }
                if (continuing && turns >= MAX_TURNS) {
                    overlay.showStatus("갤럭시", "대화가 길어져 여기서 마칩니다. 더 시키려면 버튼을 눌러 주세요")
                    delay(2000)
                }
                return
            }
            // 주변 소리로 보고 넘긴 말은 대화에 넣지 않는다.
            if (!record.ignored) history.addLast(Exchange(record.command, record.spoken))
            while (history.size > HISTORY_TURNS) history.removeFirst()
            command = ""
            refreshHints() // 화면이 바뀌었으니 새 버튼 이름을 알려 준다
            // 결과를 읽는 동안에도 듣는다. 다음 명령을 말하면 읽기를 멈추고 바로 받는다.
            // 조용하면(더 시킬 일이 없으면) 한 번 더 들어 보고 끝낸다.
            val nextTitle = "이어서 말씀하세요"
            val nextHint = if (keep) "듣는 중… 끝내려면 ‘종료’" else "듣는 중… 끝내려면 ‘그만’"
            val keyboardBefore = device.keyboardShowing()
            var next = if (record.spoken.isBlank()) {
                delay(300)
                listen(nextTitle, hint = nextHint, tone = true)
            } else {
                speakThenListen(
                    record.spoken, "갤럭시", record.spoken, nextTitle, nextHint, minStripWords = COMMAND_ECHO_WORDS,
                )
            }
            if (keep) {
                // 키보드가 올라와 있는 동안 들린 말은 사용자가 직접 치는 중에 난 소리일 수 있어 버리고 계속 듣는다.
                while (true) {
                    next = keepWaiting(next, nextTitle, nextHint) ?: return
                    if (keyboardBefore || !device.keyboardShowing()) break
                    note("이어 듣기: 키보드가 올라와 있어 들은 말을 버림 \"${(next as Result.Heard).text}\"")
                    next = listen(nextTitle, hint = nextHint)
                }
            } else if (next is Result.Failed && next.reason == Reason.NO_SPEECH) {
                note("이어 듣기: 조용해서 한 번 더 들음")
                next = listen(nextTitle, hint = nextHint)
            }
            val heard = next as? Result.Heard ?: return
            if (!keyboardBefore && device.keyboardShowing()) {
                // 듣는 사이에 사용자가 직접 글자를 치기 시작했다. 들린 말은 명령이 아닐 가능성이 크니 버리고 마친다.
                note("이어 듣기: 키보드가 올라와 들은 말을 버림 \"${heard.text}\"")
                overlay.showStatus("갤럭시", "직접 입력 중이셔서 듣기를 마칩니다")
                delay(1200)
                return
            }
            val polished = polish(heard, nextTitle)
            text = polished.text
            alternatives = polished.alternatives
        }
    }

    /**
     * 들은 말을 다듬는다: 말이 이어질 것처럼 끊겼으면 뒷말을 조금 더 들어 붙이고, 내 단어장대로 고친다.
     * "그만" 같은 끝맺음이나 바로 실행할 수 있는 명령이면 더 기다리지 않는다.
     */
    private suspend fun polish(first: Result.Heard, title: String): Result.Heard {
        var heard = first
        val wait = settings.endWait
        val apps = AppIndex(device.installedApps())
        for (round in 1..MAX_APPENDS) {
            val text = corrections.apply(heard.text)
            val ready = FastCommands.isClosing(text) ||
                FastCommands.parse(FastCommands.stripWakeName(text), apps, LocalDateTime.now()) != null
            val ms = if (ready) {
                0L
            } else {
                when (Utterance.ending(text)) {
                    Utterance.Ending.FINISHED -> wait.finishedMs
                    Utterance.Ending.UNFINISHED -> wait.unfinishedMs
                    Utterance.Ending.UNSURE -> wait.unsureMs
                }
            }
            if (ms <= 0) break
            val so = heard.text
            val more = listen(title, hint = "$so …", startTimeoutMs = ms) { "$so $it" }
            if (more !is Result.Heard) break
            note("이어서 들음: \"${more.text}\"")
            heard = heard.copy(
                text = "$so ${more.text}",
                alternatives = heard.alternatives.map { "$it ${more.text}" } + more.alternatives.map { "$so $it" },
            )
        }
        val text = corrections.apply(heard.text)
        val alternatives = heard.alternatives.map(corrections::apply).filter { it != text }.distinct().take(MAX_ALTERNATIVES)
        note(
            "들음: \"${heard.text}\"" +
                (if (text != heard.text) " → 단어장: \"$text\"" else "") +
                (if (alternatives.isEmpty()) "" else " / 다른 후보: " + alternatives.joinToString(" / ") { "\"$it\"" }),
        )
        return heard.copy(text = text, alternatives = alternatives)
    }

    /** 지금 음악·영상 소리가 나고 있는지. 듣느라 잠깐 멈췄던 음악이 다시 나올 시간을 조금 준다. */
    private suspend fun playing(wasPlaying: Boolean): Boolean {
        if (device.audioPlaying() == true) return true
        if (!wasPlaying) return false
        repeat(MUSIC_RESUME_CHECKS) {
            delay(MUSIC_RESUME_GAP_MS)
            if (device.audioPlaying() == true) return true
        }
        return false
    }

    /** 인식기 힌트를 새로 만든다. 안드로이드 13 미만은 힌트를 받지 않으므로 화면을 읽지 않는다. */
    private suspend fun refreshHints() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        // 중요한 것부터 넣는다(인식기에 넘기는 수에 한도가 있다): 내 단어장 → 명령어 → 화면 → 앱 이름.
        val words = LinkedHashSet<String>()
        words += corrections.words
        words += COMMAND_HINTS
        // 차단 앱 화면은 읽지 않고, 비밀번호 칸·입력칸 내용은 넣지 않는다.
        val screen = withTimeoutOrNull(HINT_SCREEN_MS) { device.snapshot() }
        if (screen != null && !screen.blocked) {
            screen.elements
                .filter { !it.masked && it.role != Role.INPUT && it.role != Role.TEXT && it.label.length in 2..HINT_LABEL_CHARS }
                .take(HINT_SCREEN_LABELS)
                .forEach { words += it.label }
        }
        device.installedApps().forEach { if (it.label.length <= HINT_LABEL_CHARS) words += it.label }
        hints = words.toList()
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
        shortcuts = { settings.shortcuts },
        onRecord = { record ->
            val withNotes = if (notes.isEmpty()) {
                record
            } else {
                record.copy(trace = record.trace + notes.map { TraceStep("음성", true, it) })
            }
            notes.clear()
            save(LogEntry(withNotes, settings.model))
            device.warmUp()
        },
        startRoutine = { r ->
            routine = r
            true
        },
        scrollSeconds = { settings.scrollSeconds },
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
        // 성공·실패만 기록해 첫 화면의 연결 상태에 쓴다(대화 내용은 기록하지 않는다).
        // 키를 바꾼 뒤에 끝난 옛 키의 요청은 새 키의 결과로 치지 않는다.
        val createdAt = System.currentTimeMillis()
        val tracked = TrackedLlmClient(
            ClaudeLlmClient(key, model),
            onOk = { if (createdAt >= connection.keySavedAt) connection.recordOk() },
            onFail = { e -> if (createdAt >= connection.keySavedAt) connection.recordFail(e) },
        )
        return tracked.also { llm = Triple(key, model, it) }
    }

    private fun note(text: String) {
        if (notes.size < MAX_NOTES) notes += text.take(NOTE_TEXT)
    }

    /** 화면 위에 글로 보여 주고, 설정이 켜져 있으면 소리 내어 읽는다. */
    /** 말없이 끝난 명령. 잘 됐으면 상태창에 '완료'만 잠깐 보여 준다. */
    private suspend fun quietDone(record: CommandRecord) {
        if (record.status == Status.DONE) {
            overlay.showStatus("완료", null)
            delay(QUIET_DONE_MS)
        } else {
            delay(300)
        }
    }

    private suspend fun say(text: String) {
        overlay.showStatus("갤럭시", text)
        val spoken = settings.speak && speechOut.speak(text)
        // 소리로 읽지 못했으면 읽을 시간만큼 글자를 띄워 둔다.
        delay(if (spoken) 350 else (1500L + text.length * 70L).coerceAtMost(7000L))
    }

    /**
     * '종료'라고 할 때까지 계속 듣기: 말이 들릴 때까지 다시 듣는다. 끝내는 것은 다음 경우뿐이다.
     * 사용자가 버튼을 누름(이 일이 취소됨), 화면을 끄거나 잠금, 마이크 권한이 없음,
     * 인식이 몇 분 동안 계속 바로 실패함, 배터리를 지키려고 [IDLE_LIMIT_MS] 동안 아무 말이 없음.
     *
     * 어떤 폰의 인식기는 조용할 때 '못 들음' 대신 오류를 낸다. 마이크를 한동안 열어 두었다가 난 오류는
     * 조용했던 것으로 보고 세지 않는다. 열자마자 난 오류만 진짜 오류로 세고, 점점 길게 쉬었다가 다시 듣는다.
     * @return 들은 말. 끝내야 하면 null(안내는 이미 했다).
     */
    private suspend fun keepWaiting(first: Result, title: String, hint: String): Result.Heard? {
        var result = first
        val since = android.os.SystemClock.elapsedRealtime()
        var lastStart = since - LONG_LISTEN_MS // 첫 결과는 얼마나 들었는지 모르니 조용했던 것으로 본다
        var errors = 0
        while (true) {
            val failed = result as? Result.Failed ?: return result as Result.Heard
            val listened = android.os.SystemClock.elapsedRealtime() - lastStart
            when {
                failed.reason == Reason.NO_PERMISSION -> {
                    reportListenFailure(failed)
                    return null
                }
                !screenOn() || locked() -> return null
                android.os.SystemClock.elapsedRealtime() - since > IDLE_LIMIT_MS -> {
                    overlay.showStatus("갤럭시", "30분 동안 말씀이 없어 듣기를 마칩니다. 다시 부르려면 버튼을 눌러 주세요")
                    delay(2000)
                    return null
                }
                // 말이 없었다. 마이크를 한동안 열어 두었다가 난 오류도 같은 것으로 본다.
                failed.reason == Reason.NO_SPEECH || listened >= LONG_LISTEN_MS -> {
                    errors = 0
                    if (listened < QUICK_LISTEN_MS) delay(QUICK_LISTEN_MS - listened) // 바로 끝나는 인식기가 쉴 새 없이 돌지 않게
                }
                ++errors >= MAX_LISTEN_ERRORS -> {
                    reportListenFailure(failed)
                    return null
                }
                else -> {
                    note("계속 듣기: 인식 오류 ${failed.reason}(${failed.via}) — 잠시 뒤 다시 들음")
                    if (errors >= 3) overlay.showStatus(title, "음성 인식을 다시 연결하는 중…")
                    delay(minOf(LISTEN_RETRY_MS * errors, MAX_RETRY_GAP_MS))
                }
            }
            lastStart = android.os.SystemClock.elapsedRealtime()
            result = listen(title, hint = hint)
        }
    }

    /**
     * 음악이나 연속 재생 중이면 마이크를 오래 열어 두지 않는다. 마이크가 열려 있으면 폰이 음악을 멈추고,
     * 연속 재생은 대화가 끝나야 다시 돌기 때문이다. 설정 > '음악이 나올 때도 이어 듣기'를 켜면 그래도 계속 듣는다.
     */
    private fun yieldsToMusic(musicBefore: Boolean): Boolean =
        !settings.followUpOverMusic && (routine != null || musicBefore)

    private fun screenOn(): Boolean = try {
        service.getSystemService(android.os.PowerManager::class.java)?.isInteractive != false
    } catch (e: Exception) {
        true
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
    /**
     * @param shape 중간 결과를 화면에 보이기 전에 거른다. null을 돌려주면 보이지 않는다(메아리 등).
     */
    /**
     * @param tone 마이크가 열리면 짧은 알림음을 낸다(설정이 켜져 있을 때). 앱이 말하는 중에 듣거나 뒷말을 이어 들을 때는 내지 않는다.
     * @param startTimeoutMs 0보다 크면 이 시간 안에 말이 시작되지 않을 때 '못 들음'으로 끝낸다(뒷말 이어 듣기용).
     * @param extraHints 이번 듣기에만 더 알려 줄 말(확인 질문의 '실행'·'취소' 등). 비어 있으면 [hints]를 쓴다.
     */
    private suspend fun listen(
        title: String,
        probe: Boolean = false,
        hint: String = "듣는 중…",
        tone: Boolean = false,
        startTimeoutMs: Long = 0,
        extraHints: List<String> = emptyList(),
        shape: ((String) -> String?)? = null,
    ): Result {
        if (service.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return Result.Failed(Reason.NO_PERMISSION, via = "권한 없음")
        }
        overlay.setBubbleState(BubbleState.LISTENING)
        overlay.showStatus(title, hint)
        // 듣기가 끝난 뒤 늦게 도착한 중간 결과가 닫힌 상태창을 다시 띄우지 않게 한다.
        var live = true
        val onPartial = { text: String ->
            if (live) (if (shape == null) text else shape(text))?.let { overlay.showStatus(title, it) }
        }
        val options = SpeechInput.Options(
            onPartial = onPartial,
            hints = extraHints.ifEmpty { hints },
            startTimeoutMs = startTimeoutMs,
            endSilenceMs = settings.endWait.silenceMs,
            onReady = { if (tone && live && settings.listenTone) beep() },
        )
        try {
            val path = settings.micPath
            if (path == MicPath.ACTIVITY || (path == MicPath.AUTO && settings.directMicFailed)) {
                return listenViaActivity(options)
            }
            val direct = speechIn.listen(options)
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
            val viaActivity = listenViaActivity(options)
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

    /** 듣기 시작 알림음. 소리를 못 내는 폰이면 조용히 넘어간다. */
    private fun beep() {
        try {
            val t = tone ?: ToneGenerator(AudioManager.STREAM_MUSIC, TONE_VOLUME).also { tone = it }
            t.startTone(ToneGenerator.TONE_PROP_BEEP, TONE_MS)
        } catch (e: RuntimeException) {
            // 알림음은 부가 기능
        }
    }

    private suspend fun listenViaActivity(options: SpeechInput.Options): Result {
        val request = ListenBroker.Request(options)
        ListenBroker.post(request)
        try {
            service.startActivity(
                Intent(service, ListenActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
            )
            if (withTimeoutOrNull(ACTIVITY_START_MS) { request.resumed.await() } == null) {
                return Result.Failed(Reason.ERROR, via = "듣기 화면이 열리지 않음")
            }
            return request.result.await()
        } catch (e: RuntimeException) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            return Result.Failed(Reason.ERROR, via = "듣기 화면을 열지 못함")
        } finally {
            ListenBroker.cancel()
            // 듣기 화면이 닫히고 원래 앱이 다시 앞에 올 때까지 기다린다.
            withContext(NonCancellable) { device.awaitOtherApp() }
        }
    }

    /**
     * [text]를 소리 내어 읽고 답을 듣는다. '말 끊고 대답하기'가 켜져 있으면 읽는 동안에도 마이크를 열어 두고,
     * 사용자가 말하기 시작하면 읽기를 멈추고 그 말을 받는다(앱이 다 읽을 때까지 기다릴 필요가 없다).
     *
     * 읽는 동안 들은 말은 스피커 소리(메아리)일 수 있어 [Echo]로 거른다. 메아리뿐이면 버리고 계속 듣는다.
     *
     * @param speakingTitle 읽는 동안 상태창 제목, [speakingHint] 그 아래 글
     * @param title 다 읽은 뒤 들을 때의 상태창 제목, [hint] 그 아래 글
     * @param minStripWords [Echo.residue] 참고
     */
    private suspend fun speakThenListen(
        text: String,
        speakingTitle: String,
        speakingHint: String,
        title: String,
        hint: String,
        minStripWords: Int,
        probe: Boolean = false,
        extraHints: List<String> = emptyList(),
    ): Result {
        if (!settings.speak || !settings.bargeIn || speechOut.available == false) {
            // 읽기와 듣기를 차례로 한다(읽지 못하면 읽을 시간만큼 글자를 띄워 둔다).
            say(text)
            return listen(title, probe, hint, tone = true, extraHints = extraHints)
        }
        overlay.showStatus(speakingTitle, speakingHint)
        val heardWhileSpeaking: Result.Heard? = coroutineScope {
            val speaking = launch { speechOut.speak(text) }
            try {
                while (speaking.isActive) {
                    val heard = listen(speakingTitle, hint = speakingHint, extraHints = extraHints) { partial ->
                        // 메아리가 아닌 말이 들리기 시작하면 바로 읽기를 멈춘다.
                        Echo.residue(partial, text, minStripWords).ifEmpty { null }?.also { speechOut.stop() }
                    }
                    when (heard) {
                        is Result.Heard -> {
                            val said = Echo.residue(heard.text, text, minStripWords)
                            if (said.isNotEmpty()) {
                                note("읽는 도중 들음: \"${heard.text}\"" + if (said != heard.text) " → \"$said\"" else "")
                                return@coroutineScope heard.copy(text = said)
                            }
                            note("메아리로 버림: \"${heard.text}\"")
                        }
                        // 아무 말이 없었으면 읽기가 끝날 때까지 다시 듣는다. 듣기 자체가 안 되면 다 읽은 뒤에 평소처럼 듣는다.
                        is Result.Failed -> if (heard.reason != Reason.NO_SPEECH) {
                            note("읽는 동안 듣기 실패: ${SpeechInput.describe(heard)}")
                            break
                        }
                    }
                }
                speaking.join()
                null
            } finally {
                if (speaking.isActive) {
                    speechOut.stop()
                    speaking.cancel()
                }
            }
        }
        return heardWhileSpeaking ?: listen(title, probe, hint, tone = true, extraHints = extraHints)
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
                    val voice = launch { confirmByVoice(request, answer) }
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

    /**
     * 확인 질문에 말로 답을 받는다. 질문을 읽는 도중에도 듣고, 분명한 답이 나올 때까지(또는 시간이 다 될 때까지) 계속 듣는다.
     * 승인·거절이 분명하지 않은 말에는 한 번만 다시 묻는다.
     */
    private suspend fun confirmByVoice(request: ConfirmRequest, answer: CompletableDeferred<Boolean>) {
        val title = "확인: ‘실행’ 또는 ‘취소’"
        val hint = "듣는 중… ‘실행’ 또는 ‘취소’라고 말씀하세요"
        var heard = speakThenListen(
            request.spoken, title, hint, title, hint, minStripWords = CONFIRM_ECHO_WORDS, extraHints = CONFIRM_HINTS,
        )
        var reasked = false
        while (true) {
            val decided = (heard as? Result.Heard)?.let { YesNo.parse(it.text) }
            note(
                "확인 듣기: ${SpeechInput.describe(heard)} → " +
                    when (decided) {
                        true -> "승인"
                        false -> "거절"
                        null -> "판단 못함"
                    },
            )
            if (decided != null) {
                answer.complete(decided)
                return
            }
            heard = when {
                heard is Result.Heard && !reasked -> {
                    reasked = true
                    speakThenListen(REASK, title, REASK, title, hint, minStripWords = CONFIRM_ECHO_WORDS, extraHints = CONFIRM_HINTS)
                }
                heard is Result.Failed && heard.reason in VOICE_UNUSABLE -> {
                    overlay.showStatus("확인을 기다리는 중", "말로 답을 들을 수 없습니다. 아래 버튼을 눌러 주세요")
                    return
                }
                else -> {
                    if (heard is Result.Failed && heard.reason != Reason.NO_SPEECH) delay(RETRY_GAP_MS)
                    // 바로 듣기가 연달아 조용하면 듣기 화면 방식으로도 들어 본다(백그라운드 마이크가 막힌 폰).
                    listen(title, probe = true, hint = hint, extraHints = CONFIRM_HINTS)
                }
            }
        }
    }

    override suspend fun ask(question: String): String? {
        overlay.showStatus("갤럭시", question)
        val heard = speakThenListen(question, "갤럭시", question, question, "듣는 중…", minStripWords = COMMAND_ECHO_WORDS)
        val answer = (heard as? Result.Heard)?.let { polish(it, question).text }
        overlay.showStatus("처리하는 중", command.ifBlank { null })
        return answer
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
                val viaActivity = listenViaActivity(SpeechInput.Options(onPartial = { overlay.showStatus(second, it) }))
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
        const val QUIET_DONE_MS = 700L

        /** 계속 듣기에서 아무 말 없이 이만큼 지나면 배터리를 지키려고 마친다. */
        const val IDLE_LIMIT_MS = 30 * 60 * 1000L
        /** 계속 듣기에서 마이크를 열자마자 나는 오류가 이만큼 연달아 나면 마친다(쉬는 시간이 늘어나 몇 분쯤). */
        const val MAX_LISTEN_ERRORS = 30
        const val LISTEN_RETRY_MS = 600L
        const val MAX_RETRY_GAP_MS = 8000L
        /** 이만큼 넘게 듣다가 끝났으면(오류여도) 말이 없었던 것으로 본다. */
        const val LONG_LISTEN_MS = 3000L
        /** 듣기 한 번이 이보다 짧게 끝나면 다시 듣기 전에 이만큼은 쉰다. */
        const val QUICK_LISTEN_MS = 800L
        const val TAG = "GalaxyVoice"
        const val SILENT_TRIES = 2

        /** '바로 듣기 실패 → 듣기 화면 성공'이 이만큼 거듭되면 듣기 화면 방식으로 굳힌다. */
        const val FAIL_EVIDENCE = 2

        /** 한 번 부른 뒤 버튼 없이 이어서 시킬 수 있는 명령 수. 주변 소리에 끝없이 반응하지 않게 한다. */
        const val MAX_TURNS = 10
        const val CRASH_TEXT = 4000

        /** 이어지는 대화에서 Claude에게 함께 알려 주는 앞선 대화의 수. */
        const val HISTORY_TURNS = 3
        const val ACTIVITY_START_MS = 5_000L
        const val CONFIRM_MS = 45_000L
        const val REASK = "‘실행’ 또는 ‘취소’로 말씀해 주세요."
        val VOICE_UNUSABLE = setOf(Reason.NO_PERMISSION, Reason.UNAVAILABLE, Reason.NETWORK)
        const val RETRY_GAP_MS = 500L

        /** 메아리 거르기: 확인 답은 앞 낱말 하나라도 메아리면 떼고, 명령은 둘 이상일 때만 뗀다([Echo.residue]). */
        const val CONFIRM_ECHO_WORDS = 1
        const val COMMAND_ECHO_WORDS = 2
        const val MAX_NOTES = 20
        const val NOTE_TEXT = 200
        const val SCREEN_TEST_LINES = 25

        /** 말이 끊긴 것 같을 때 뒷말을 붙여 듣는 최대 횟수. */
        const val ROUTINE_STATUS_MS = 3500L
        const val ROUTINE_END_MS = 2500L
        const val MUSIC_RESUME_CHECKS = 4
        const val MUSIC_RESUME_GAP_MS = 200L
        const val MAX_APPENDS = 3
        const val MAX_ALTERNATIVES = 4
        const val HINT_SCREEN_MS = 700L
        const val HINT_LABEL_CHARS = 12
        const val HINT_SCREEN_LABELS = 40
        const val TONE_VOLUME = 60
        const val TONE_MS = 120
        val COMMAND_HINTS = listOf(
            "열어", "눌러", "보내", "카톡", "문자", "전화", "검색", "뒤로", "홈", "그만", "갤럭시",
            "다음 곡", "이전 곡", "재생", "일시정지", "음악", "노래",
        )
        val CONFIRM_HINTS = listOf("실행", "취소", "응", "아니", "네", "아니요", "보내", "그만")
    }
}
