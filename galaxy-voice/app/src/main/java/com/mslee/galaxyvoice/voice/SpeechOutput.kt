package com.mslee.galaxyvoice.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/** 한국어로 소리 내어 읽는다(폰에 깔린 TTS 엔진 사용). 다 읽을 때까지 기다렸다가 돌아온다. */
class SpeechOutput(context: Context) {
    private val app = context.applicationContext
    private val audio = app.getSystemService(AudioManager::class.java)
    private val ready = CompletableDeferred<Boolean>()
    private val waiting = ConcurrentHashMap<String, CancellableContinuation<Boolean>>()
    private val counter = AtomicInteger()
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attributes)
        .build()

    private val tts: TextToSpeech = TextToSpeech(app) { status -> onInit(status) }

    /** 준비가 끝났고 한국어를 읽을 수 있는지. 아직 준비 중이면 null. */
    val available: Boolean? get() = if (ready.isCompleted) ready.getCompleted() else null

    private fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            ready.complete(false)
            return
        }
        val language = try {
            tts.setLanguage(Locale.KOREAN)
        } catch (e: Exception) {
            TextToSpeech.LANG_NOT_SUPPORTED
        }
        val ok = language != TextToSpeech.LANG_MISSING_DATA && language != TextToSpeech.LANG_NOT_SUPPORTED
        if (ok) {
            tts.setAudioAttributes(attributes)
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) = finish(utteranceId, true)

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) = finish(utteranceId, false)
                override fun onError(utteranceId: String?, errorCode: Int) = finish(utteranceId, false)
                override fun onStop(utteranceId: String?, interrupted: Boolean) = finish(utteranceId, false)
            })
        }
        ready.complete(ok)
    }

    private fun finish(id: String?, completed: Boolean) {
        val cont = waiting.remove(id ?: return) ?: return
        if (cont.isActive) cont.resume(completed)
    }

    /** @return 끝까지 읽었으면 true. 읽을 수 없거나 중간에 끊겼으면 false. */
    suspend fun speak(text: String): Boolean {
        if (text.isBlank()) return true
        if (withTimeoutOrNull(READY_WAIT_MS) { ready.await() } != true) return false
        val id = "gv-" + counter.incrementAndGet()
        val limit = (3_000L + text.length * 250L).coerceAtMost(60_000L)
        audio.requestAudioFocus(focusRequest)
        try {
            val done = withTimeoutOrNull(limit) {
                suspendCancellableCoroutine { cont ->
                    waiting[id] = cont
                    cont.invokeOnCancellation {
                        waiting.remove(id)
                        stop()
                    }
                    val queued = try {
                        tts.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), id)
                    } catch (e: Exception) {
                        TextToSpeech.ERROR
                    }
                    if (queued != TextToSpeech.SUCCESS) finish(id, false)
                }
            }
            if (done == null) waiting.remove(id)
            return done == true
        } finally {
            audio.abandonAudioFocusRequest(focusRequest)
        }
    }

    fun stop() {
        try {
            tts.stop()
        } catch (e: Exception) {
            // 엔진이 이미 내려간 경우
        }
    }

    fun shutdown() {
        stop()
        try {
            tts.shutdown()
        } catch (e: Exception) {
            // 엔진이 이미 내려간 경우
        }
    }

    private companion object {
        const val READY_WAIT_MS = 4_000L
    }
}
