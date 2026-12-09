package com.mslee.galaxyvoice.voice

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.mslee.galaxyvoice.data.AppSettings
import com.mslee.galaxyvoice.data.RecognizerChoice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * 한국어 음성을 한 번 듣고 글로 바꾼다. 폰에 깔린 음성 인식 서비스(구글·삼성)를 쓴다.
 * 설정의 '음성 인식 엔진'에 따라 구글 또는 폰 기본 인식을 먼저 쓰고, 안 되면 다른 쪽으로 한 번 더 시도한다.
 */
class SpeechInput(private val context: Context, private val settings: AppSettings) {

    sealed interface Result {
        /**
         * @param alternatives 인식기가 함께 준 다른 후보(가능성 높은 순, [text] 제외).
         *   짧은 이름을 잘못 들었을 때 다른 후보에서 맞는 이름을 고르는 데 쓴다.
         */
        data class Heard(val text: String, val via: String, val alternatives: List<String> = emptyList()) : Result
        data class Failed(val reason: Reason, val code: Int = 0, val via: String = "") : Result
    }

    /**
     * 듣기 한 번의 선택 사항.
     * @param hints 나올 법한 말(앱 이름, 화면의 버튼 이름, 내 단어장). 안드로이드 13 이상에서 인식기에 미리 알려 준다.
     * @param startTimeoutMs 마이크가 열린 뒤 이 시간 안에 말이 시작되지 않으면 '못 들음'으로 끝낸다. 0이면 인식기에 맡긴다.
     *   말이 끊겼을 때 뒷말을 잠깐만 더 들어 볼 때 쓴다.
     * @param endSilenceMs 말이 멈춘 뒤 이만큼 조용해야 끝난 것으로 보라고 인식기에 요청한다(따르지 않는 인식기도 있다).
     * @param onReady 마이크가 열려 말을 들을 준비가 됐을 때(듣기 시작 알림음용).
     */
    class Options(
        val onPartial: (String) -> Unit = {},
        val hints: List<String> = emptyList(),
        val startTimeoutMs: Long = 0,
        val endSilenceMs: Long = 0,
        val onReady: () -> Unit = {},
    )

    enum class Reason {
        /** 아무 말도 듣지 못했다. */
        NO_SPEECH,
        NO_PERMISSION,
        NETWORK,
        /** 음성 인식 서비스가 없거나 한국어를 지원하지 않는다. */
        UNAVAILABLE,
        BUSY,
        ERROR,
    }

    suspend fun listen(onPartial: (String) -> Unit): Result = listen(Options(onPartial = onPartial))

    suspend fun listen(options: Options = Options()): Result = withContext(Dispatchers.Main) {
        var failure: Result.Failed? = null
        val auto = settings.recognizerChoice == RecognizerChoice.AUTO
        for (component in candidates()) {
            var result = listenOnce(component, options)
            if (result is Result.Failed && result.reason == Reason.BUSY) {
                delay(350) // 직전 듣기가 아직 정리되지 않았을 때
                result = listenOnce(component, options)
            }
            when (result) {
                is Result.Heard -> {
                    if (auto) settings.recognizer = component?.flattenToString() ?: DEFAULT_MARK
                    return@withContext result
                }
                is Result.Failed -> {
                    // 마이크는 열렸는데 말이 없었던 것이면 다른 인식 서비스로 바꿔도 소용없다.
                    if (result.reason == Reason.NO_SPEECH) return@withContext result
                    // 그 밖의 실패(권한·인터넷·오류)는 인식 서비스 쪽 사정일 수 있으니 다음 서비스로 넘어간다.
                    // 끝내 안 되면 가장 먼저 난 구체적인 실패를 알려 준다.
                    val first = failure
                    if (first == null || first.reason == Reason.UNAVAILABLE) failure = result
                }
            }
        }
        failure ?: Result.Failed(Reason.UNAVAILABLE)
    }

    /** 시험 화면에 보여 줄, 이 폰의 음성 인식 서비스 목록. */
    fun describeServices(): String {
        val services = context.packageManager
            .queryIntentServices(Intent("android.speech.RecognitionService"), 0)
            .mapNotNull { it.serviceInfo?.packageName }
            .distinct()
        return if (services.isEmpty()) "음성 인식 서비스 없음" else services.joinToString(", ")
    }

    /**
     * 시도할 인식 서비스 순서. null은 폰의 기본 음성 인식.
     * 자동: 이 폰에서 마지막으로 된 것 → 구글 → 기본. 처음에는 한국어 이름을 더 잘 알아듣는 구글을 먼저 쓴다.
     */
    private fun candidates(): List<ComponentName?> {
        val list = ArrayList<ComponentName?>()
        fun add(c: ComponentName?) {
            if (c !in list) list += c
        }
        val google = GOOGLE.takeIf { installed(it) }
        when (settings.recognizerChoice) {
            RecognizerChoice.GOOGLE -> {
                google?.let(::add)
                add(null)
            }
            RecognizerChoice.DEVICE -> {
                add(null)
                google?.let(::add)
            }
            RecognizerChoice.AUTO -> {
                when (val remembered = settings.recognizer) {
                    null -> Unit
                    DEFAULT_MARK -> add(null)
                    else -> ComponentName.unflattenFromString(remembered)?.takeIf { installed(it) }?.let(::add)
                }
                google?.let(::add)
                add(null)
            }
        }
        return list
    }

    /** 설정 화면에 보여 줄, 지금 먼저 쓰는 인식 서비스. */
    fun describeChoice(): String = when (val first = candidates().firstOrNull()) {
        null -> "폰 기본 음성 인식"
        GOOGLE -> "구글 음성 인식"
        else -> first.packageName
    }

    private fun installed(component: ComponentName): Boolean = try {
        context.packageManager.getServiceInfo(component, 0)
        true
    } catch (e: Exception) {
        false
    }

    private suspend fun listenOnce(component: ComponentName?, options: Options): Result {
        val via = component?.packageName ?: "기본"
        val result = withTimeoutOrNull(MAX_LISTEN_MS) {
            suspendCancellableCoroutine { cont ->
                val recognizer = try {
                    if (component != null) {
                        SpeechRecognizer.createSpeechRecognizer(context, component)
                    } else {
                        SpeechRecognizer.createSpeechRecognizer(context)
                    }
                } catch (e: Exception) {
                    cont.resume(Result.Failed(Reason.UNAVAILABLE, via = via))
                    return@suspendCancellableCoroutine
                }
                // 듣기가 끝났거나 취소된 뒤에 늦게 도착한 결과는 버린다.
                val finished = AtomicBoolean(false)
                val handler = Handler(Looper.getMainLooper())
                var noStart: Runnable? = null
                fun release() {
                    noStart?.let(handler::removeCallbacks)
                    try {
                        recognizer.cancel()
                    } catch (e: Exception) {
                        // 이미 끊긴 경우
                    }
                    try {
                        recognizer.destroy()
                    } catch (e: Exception) {
                        // 이미 정리된 경우
                    }
                }

                fun finish(result: Result) {
                    if (!finished.compareAndSet(false, true)) return
                    release()
                    if (cont.isActive) cont.resume(result)
                }
                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onResults(results: Bundle?) {
                        val all = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }
                            .orEmpty()
                        val text = all.firstOrNull()
                        finish(
                            if (text == null) {
                                Result.Failed(Reason.NO_SPEECH, SpeechRecognizer.ERROR_NO_MATCH, via)
                            } else {
                                Result.Heard(text, via, all.drop(1).filter { it != text }.distinct().take(MAX_ALTERNATIVES))
                            },
                        )
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                        if (!text.isNullOrBlank() && !finished.get()) {
                            speechStarted()
                            options.onPartial(text)
                        }
                    }

                    override fun onError(error: Int) = finish(Result.Failed(reasonOf(error), error, via))
                    override fun onReadyForSpeech(params: Bundle?) {
                        if (finished.get()) return
                        noStart?.let(handler::removeCallbacks)
                        if (options.startTimeoutMs > 0) {
                            noStart = Runnable { finish(Result.Failed(Reason.NO_SPEECH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT, via)) }
                                .also { handler.postDelayed(it, options.startTimeoutMs) }
                        }
                        options.onReady()
                    }

                    override fun onBeginningOfSpeech() = speechStarted()

                    fun speechStarted() {
                        noStart?.let(handler::removeCallbacks)
                        noStart = null
                    }

                    override fun onRmsChanged(rmsdB: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() = Unit
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                })
                // 취소는 그 자리에서 표시하고, 음성 인식기는 메인 스레드에서만 다룰 수 있어 정리만 넘긴다.
                cont.invokeOnCancellation {
                    if (finished.compareAndSet(false, true)) handler.post { release() }
                }
                try {
                    noStart = Runnable { finish(Result.Failed(Reason.UNAVAILABLE, via = via)) }
                        .also { handler.postDelayed(it, SERVICE_READY_MS) }
                    recognizer.startListening(recognizerIntent(options))
                } catch (e: Exception) {
                    finish(Result.Failed(Reason.UNAVAILABLE, via = via))
                }
            }
        }
        return result ?: Result.Failed(Reason.NO_SPEECH, via = via)
    }

    private fun recognizerIntent(options: Options) = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, LANGUAGE)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, LANGUAGE)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        // 첫 후보가 이름을 잘못 들었을 때 다른 후보에서 고를 수 있게 여러 개 받는다.
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, MAX_ALTERNATIVES + 1)
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        if (options.endSilenceMs > 0) {
            // 숨 고르는 사이에 말을 끊지 말라는 요청. 따르지 않는 인식기도 있어 뒷말 이어 듣기를 따로 둔다.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, options.endSilenceMs)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, options.endSilenceMs)
        }
        if (options.hints.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(options.hints.take(MAX_HINTS)))
        }
    }

    companion object {
        private const val LANGUAGE = "ko-KR"
        /** 긴 문장도 끝까지 듣도록 넉넉히. 인식기가 말이 끝났다고 보면 그 전에 끝난다. */
        private const val MAX_LISTEN_MS = 30_000L
        private const val SERVICE_READY_MS = 5_000L
        private const val MAX_ALTERNATIVES = 4
        private const val MAX_HINTS = 100

        /** 자동 모드에서 '폰 기본 인식'이 됐다는 표시(구글을 먼저 쓰지 않게). */
        private const val DEFAULT_MARK = "default"
        private val GOOGLE = ComponentName(
            "com.google.android.googlequicksearchbox",
            "com.google.android.voicesearch.serviceapi.GoogleRecognitionService",
        )

        fun reasonOf(error: Int): Reason = when (error) {
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT, SpeechRecognizer.ERROR_NO_MATCH -> Reason.NO_SPEECH
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> Reason.NO_PERMISSION
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> Reason.NETWORK
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> Reason.BUSY
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> Reason.UNAVAILABLE
            else -> Reason.ERROR
        }

        /** 시험 결과와 기록에 쓰는 설명. */
        fun describe(result: Result): String = when (result) {
            is Result.Heard -> "성공 — \"${result.text}\" (인식 서비스: ${result.via})" +
                if (result.alternatives.isEmpty()) "" else " 다른 후보: " + result.alternatives.joinToString(" / ") { "\"$it\"" }
            is Result.Failed -> "실패 — ${reasonLabel(result.reason)} (오류 코드 ${result.code}, 인식 서비스: ${result.via})"
        }

        fun reasonLabel(reason: Reason): String = when (reason) {
            Reason.NO_SPEECH -> "아무 말도 듣지 못함"
            Reason.NO_PERMISSION -> "마이크 권한 없음 또는 마이크 사용이 막힘"
            Reason.NETWORK -> "인터넷 연결 문제"
            Reason.UNAVAILABLE -> "음성 인식 서비스를 쓸 수 없음"
            Reason.BUSY -> "음성 인식이 다른 일로 바쁨"
            Reason.ERROR -> "음성 인식 오류"
        }
    }
}
