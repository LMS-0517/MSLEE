package com.mslee.galaxyvoice.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/** 읽는 속도·높낮이·목소리. */
data class Tuning(val rate: Float = 1f, val pitch: Float = 1f, val voice: String? = null)

/** 설정에서 고를 수 있는 한국어 목소리 하나. */
data class VoiceChoice(val name: String, val label: String)

/**
 * 한국어로 소리 내어 읽는다(폰에 깔린 TTS 엔진 사용). 다 읽을 때까지 기다렸다가 돌아온다.
 * 엔진이 업데이트되거나 꺼져서 연결이 끊기면 한 번 다시 연결해 본다.
 *
 * @param tuning 읽기 직전마다 불러 속도·높낮이·목소리를 맞춘다(설정을 바꾸면 다음 말부터 반영).
 */
class SpeechOutput(context: Context, private val tuning: () -> Tuning = { Tuning() }) {
    private val app = context.applicationContext
    private val audio = app.getSystemService(AudioManager::class.java)
    private val waiting = ConcurrentHashMap<String, CancellableContinuation<Boolean>>()
    private val counter = AtomicInteger()
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attributes)
        .build()

    /** TTS 엔진과의 연결 하나. 연결이 죽으면 통째로 새로 만든다. */
    private inner class Engine {
        val ready = CompletableDeferred<Boolean>()
        val tts: TextToSpeech = TextToSpeech(app) { status -> onInit(status) }
        private var applied: Tuning? = null

        /** 바뀐 것이 있을 때만 엔진에 반영한다. 고른 목소리가 없어졌으면 한국어 기본 목소리로 읽는다. */
        fun tune(t: Tuning) {
            if (t == applied) return
            applied = t
            try {
                tts.setSpeechRate(t.rate)
                tts.setPitch(t.pitch)
                val voice = t.voice?.let { name -> tts.voices?.firstOrNull { it.name == name } }
                if (voice != null) tts.voice = voice else tts.setLanguage(Locale.KOREAN)
            } catch (e: Exception) {
                // 엔진이 값을 받지 않으면 기본값으로 읽는다
            }
        }

        fun koreanVoices(): List<Voice> = try {
            tts.voices.orEmpty()
                .filter { it.locale.language == Locale.KOREAN.language }
                .sortedWith(compareBy({ it.isNetworkConnectionRequired }, { it.name }))
        } catch (e: Exception) {
            emptyList()
        }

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
    }

    @Volatile private var engine = Engine()
    private var rebuiltAt = 0L

    /** 준비가 끝났고 한국어를 읽을 수 있는지. 아직 준비 중이면 null. */
    val available: Boolean? get() = engine.ready.let { if (it.isCompleted) it.getCompleted() else null }

    private fun finish(id: String?, completed: Boolean) {
        val cont = waiting.remove(id ?: return) ?: return
        if (cont.isActive) cont.resume(completed)
    }

    private enum class Outcome { DONE, INTERRUPTED, ENGINE_FAILED }

    /** @return 끝까지 읽었으면 true. 읽을 수 없거나 중간에 끊겼으면 false. */
    suspend fun speak(text: String): Boolean {
        if (text.isBlank()) return true
        val first = speakOnce(text)
        if (first != Outcome.ENGINE_FAILED) return first == Outcome.DONE
        // 엔진과의 연결이 죽었거나 한국어 음성이 나중에 설치된 경우를 위해, 잠깐의 간격을 두고 새로 연결해 본다.
        val now = SystemClock.elapsedRealtime()
        if (rebuiltAt != 0L && now - rebuiltAt < REBUILD_GAP_MS) return false
        rebuiltAt = now
        engine.shutdown()
        engine = Engine()
        return speakOnce(text) == Outcome.DONE
    }

    private suspend fun speakOnce(text: String): Outcome {
        val current = engine
        if (withTimeoutOrNull(READY_WAIT_MS) { current.ready.await() } != true) return Outcome.ENGINE_FAILED
        current.tune(tuning())
        val id = "gv-" + counter.incrementAndGet()
        val limit = (3_000L + text.length * 250L).coerceAtMost(60_000L)
        var rejected = false
        audio.requestAudioFocus(focusRequest)
        try {
            val done = withTimeoutOrNull(limit) {
                suspendCancellableCoroutine { cont ->
                    waiting[id] = cont
                    cont.invokeOnCancellation {
                        waiting.remove(id)
                        current.stop()
                    }
                    val queued = try {
                        current.tts.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), id)
                    } catch (e: Exception) {
                        TextToSpeech.ERROR
                    }
                    if (queued != TextToSpeech.SUCCESS) {
                        rejected = true
                        finish(id, false)
                    }
                }
            }
            if (done == null) waiting.remove(id)
            return when {
                done == true -> Outcome.DONE
                rejected -> Outcome.ENGINE_FAILED
                else -> Outcome.INTERRUPTED
            }
        } finally {
            audio.abandonAudioFocusRequest(focusRequest)
        }
    }

    fun stop() = engine.stop()

    /** 이 폰의 한국어 목소리 목록(설정 화면용). 엔진을 쓸 수 없으면 빈 목록. */
    suspend fun voices(): List<VoiceChoice> {
        val current = engine
        if (withTimeoutOrNull(READY_WAIT_MS) { current.ready.await() } != true) return emptyList()
        return current.koreanVoices().mapIndexed { i, v ->
            val extra = buildList {
                if (v.isNetworkConnectionRequired) add("인터넷 필요")
                if (v.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true) add("내려받기 필요")
            }
            VoiceChoice(v.name, "목소리 ${i + 1}" + (if (extra.isEmpty()) "" else " (${extra.joinToString(", ")})") + " · ${v.name}")
        }
    }

    fun shutdown() = engine.shutdown()

    private companion object {
        const val READY_WAIT_MS = 4_000L

        /** 엔진을 새로 연결해 보는 최소 간격. 엔진이 아예 없는 폰에서 말할 때마다 다시 만들지 않게 한다. */
        const val REBUILD_GAP_MS = 60_000L
    }
}
