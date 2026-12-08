package com.mslee.galaxyvoice.voice

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.mslee.galaxyvoice.data.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * 한국어 음성을 한 번 듣고 글로 바꾼다. 폰에 깔린 음성 인식 서비스(구글·삼성)를 쓴다.
 * 기본 인식 서비스가 동작하지 않으면 구글 인식 서비스로 한 번 더 시도하고, 된 쪽을 기억해 둔다.
 */
class SpeechInput(private val context: Context, private val settings: AppSettings) {

    sealed interface Result {
        data class Heard(val text: String, val via: String) : Result
        data class Failed(val reason: Reason, val code: Int = 0, val via: String = "") : Result
    }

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

    suspend fun listen(onPartial: (String) -> Unit = {}): Result = withContext(Dispatchers.Main) {
        var last: Result = Result.Failed(Reason.UNAVAILABLE)
        for (component in candidates()) {
            var result = listenOnce(component, onPartial)
            if (result is Result.Failed && result.reason == Reason.BUSY) {
                delay(350) // 직전 듣기가 아직 정리되지 않았을 때
                result = listenOnce(component, onPartial)
            }
            last = result
            when (result) {
                is Result.Heard -> {
                    settings.recognizer = component?.flattenToString()
                    return@withContext result
                }
                is Result.Failed -> {
                    // 말을 안 했거나 인터넷·권한 문제면 다른 인식 서비스로 바꿔도 소용없다.
                    if (result.reason != Reason.UNAVAILABLE && result.reason != Reason.ERROR) return@withContext result
                }
            }
        }
        last
    }

    /** 시험 화면에 보여 줄, 이 폰의 음성 인식 서비스 목록. */
    fun describeServices(): String {
        val services = context.packageManager
            .queryIntentServices(Intent("android.speech.RecognitionService"), 0)
            .mapNotNull { it.serviceInfo?.packageName }
            .distinct()
        return if (services.isEmpty()) "음성 인식 서비스 없음" else services.joinToString(", ")
    }

    private fun candidates(): List<ComponentName?> {
        val list = ArrayList<ComponentName?>()
        settings.recognizer?.let { ComponentName.unflattenFromString(it) }?.takeIf { installed(it) }?.let { list += it }
        list += null // 폰의 기본 음성 인식
        if (installed(GOOGLE) && GOOGLE !in list) list += GOOGLE
        return list
    }

    private fun installed(component: ComponentName): Boolean = try {
        context.packageManager.getServiceInfo(component, 0)
        true
    } catch (e: Exception) {
        false
    }

    private suspend fun listenOnce(component: ComponentName?, onPartial: (String) -> Unit): Result {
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
                var finished = false
                fun release() {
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
                    if (finished) return
                    finished = true
                    release()
                    if (cont.isActive) cont.resume(result)
                }
                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onResults(results: Bundle?) {
                        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
                        finish(if (text.isNullOrEmpty()) Result.Failed(Reason.NO_SPEECH, SpeechRecognizer.ERROR_NO_MATCH, via) else Result.Heard(text, via))
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                        if (!text.isNullOrBlank() && !finished) onPartial(text)
                    }

                    override fun onError(error: Int) = finish(Result.Failed(reasonOf(error), error, via))
                    override fun onReadyForSpeech(params: Bundle?) = Unit
                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rmsdB: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() = Unit
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                })
                // 음성 인식기는 메인 스레드에서만 다룰 수 있다.
                cont.invokeOnCancellation {
                    Handler(Looper.getMainLooper()).post {
                        if (!finished) {
                            finished = true
                            release()
                        }
                    }
                }
                try {
                    recognizer.startListening(recognizerIntent())
                } catch (e: Exception) {
                    finish(Result.Failed(Reason.UNAVAILABLE, via = via))
                }
            }
        }
        return result ?: Result.Failed(Reason.NO_SPEECH, via = via)
    }

    private fun recognizerIntent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, LANGUAGE)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, LANGUAGE)
        .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)

    companion object {
        private const val LANGUAGE = "ko-KR"
        private const val MAX_LISTEN_MS = 20_000L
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
            is Result.Heard -> "성공 — \"${result.text}\" (인식 서비스: ${result.via})"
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
