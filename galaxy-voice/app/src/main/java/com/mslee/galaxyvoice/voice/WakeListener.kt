package com.mslee.galaxyvoice.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import com.mslee.galaxyvoice.core.voice.WakeDetector
import com.mslee.galaxyvoice.core.voice.WakeMatcher
import com.mslee.galaxyvoice.data.ModelStore
import java.io.File
import java.util.concurrent.locks.ReentrantLock

/**
 * 마이크를 계속 들으며 "갤럭시"라고 부르는지 지켜본다. 소리는 폰 안에서만 처리하고 저장하지 않는다.
 * 호출어를 알아들으면 마이크를 놓고 [onWake]를 한 번 부른 뒤 스스로 끝난다(다시 들으려면 [start]).
 * 알림은 모두 화면을 그리는 스레드에서 온다.
 *
 * @param onHeard 받아 적은 말과 호출어로 인정했는지(호출어 시험 화면·진단용)
 * @param onState 지금 상태를 한 줄로(설정 화면에 보여 준다)
 */
class WakeListener(
    private val context: Context,
    private val store: ModelStore,
    private val matcher: () -> WakeMatcher,
    private val onWake: (WakeDetector.Wake) -> Unit,
    private val onHeard: (text: String, matched: Boolean) -> Unit = { _, _ -> },
    private val onState: (String) -> Unit = {},
) {
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var worker: Worker? = null

    val running: Boolean get() = worker?.isAlive == true

    fun start() {
        if (running) return
        worker = Worker().also { it.start() }
    }

    /** 듣기를 멈춘다. 마이크는 곧(수십 밀리초 안에) 놓인다. */
    fun stop() {
        worker?.quit = true
        worker = null
    }

    private inner class Worker : Thread("wake-listener") {
        @Volatile
        var quit = false

        /** 이 스레드가 아직 지금의 듣기일 때만 알린다(멈춘 뒤 늦게 온 알림은 버린다). */
        private fun tell(block: () -> Unit) {
            main.post { if (!quit) block() }
        }

        override fun run() {
            // 엔진과 마이크는 한 번에 한 곳에서만 쓴다. 앞의 듣기가 마이크를 놓을 때까지 기다린다.
            LOCK.lock()
            var record: AudioRecord? = null
            try {
                if (quit) return
                if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    tell { onState("마이크 권한이 없어 호출어를 들을 수 없습니다.") }
                    return
                }
                tell { onState("호출어 엔진을 준비하는 중…") }
                val engine = engine(context, store)
                if (quit) return
                engine.reset()
                val audio = context.getSystemService(AudioManager::class.java)
                val detector = WakeDetector(engine::transcribe, matcher) { text, matched -> tell { onHeard(text, matched) } }
                val minimum = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val mic = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    // 받아 적는 동안(수백 밀리초) 들어온 소리를 잃지 않게 넉넉히 잡는다.
                    maxOf(minimum, RATE * 2 * BUFFER_SECONDS),
                )
                record = mic
                if (mic.state != AudioRecord.STATE_INITIALIZED) {
                    tell { onState("마이크를 열지 못했습니다. 다른 앱이 쓰고 있는지 확인해 주세요.") }
                    return
                }
                mic.startRecording()
                if (mic.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    tell { onState("마이크가 시작되지 않았습니다. 다른 앱이 쓰고 있는지 확인해 주세요.") }
                    return
                }
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                tell { onState(LISTENING) }
                val pcm = ShortArray(WakeDetector.FRAME)
                var frames = 0
                var silentFrames = 0
                var inCall = false
                var toldSilent = false
                while (!quit) {
                    var got = 0
                    while (got < pcm.size && !quit) {
                        val n = mic.read(pcm, got, pcm.size - got)
                        if (n <= 0) {
                            tell { onState("마이크에서 소리를 읽지 못했습니다(오류 $n).") }
                            return
                        }
                        got += n
                    }
                    if (quit) return
                    // 통화 중에는 듣지 않는다(1초에 한 번 확인).
                    if (frames++ % CALL_CHECK_FRAMES == 0) {
                        val mode = audio?.mode
                        inCall = mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION ||
                            mode == AudioManager.MODE_RINGTONE
                        if (inCall) detector.reset()
                    }
                    if (inCall) continue
                    var loud = false
                    val frame = FloatArray(pcm.size) {
                        if (pcm[it].toInt() != 0) loud = true
                        pcm[it] / 32768f
                    }
                    // 표본이 전부 0이면 마이크가 막힌 것이다(다른 앱이 쓰는 중이거나, 화면이 꺼져 시스템이 막음).
                    silentFrames = if (loud) 0 else silentFrames + 1
                    if (silentFrames == SILENT_FRAMES && !toldSilent) {
                        toldSilent = true
                        tell { onState("마이크에서 소리가 전혀 들어오지 않습니다. 다른 앱이 마이크를 쓰는 중일 수 있습니다.") }
                    } else if (loud && toldSilent) {
                        toldSilent = false
                        tell { onState(LISTENING) }
                    }
                    val wake = detector.feed(frame, engine.speech(frame)) ?: continue
                    // 마이크를 먼저 놓아야 이어지는 음성 인식(구글)이 바로 들을 수 있다.
                    release(mic)
                    record = null
                    main.post {
                        if (!quit) {
                            quit = true
                            if (worker === this) worker = null
                            onState("호출어를 들었습니다.")
                            onWake(wake)
                        }
                    }
                    return
                }
            } catch (e: Throwable) {
                // 네이티브 라이브러리를 못 불러오거나(UnsatisfiedLinkError) 모델이 깨진 경우도 여기로 온다.
                Log.e(TAG, "호출어 듣기 실패", e)
                tell { onState("호출어 엔진을 쓸 수 없습니다: ${e.javaClass.simpleName} ${e.message.orEmpty().take(ERROR_TEXT)}") }
            } finally {
                record?.let(::release)
                LOCK.unlock()
            }
        }

        private fun release(record: AudioRecord) {
            try {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
            } catch (e: Exception) {
                // 이미 멈춘 것
            }
            record.release()
        }
    }

    companion object {
        private const val TAG = "GalaxyWake"
        const val LISTENING = "‘갤럭시’를 기다리는 중"
        private const val RATE = WakeDetector.SAMPLE_RATE
        private const val BUFFER_SECONDS = 4
        private const val CALL_CHECK_FRAMES = 31
        private const val SILENT_FRAMES = 31 * 20
        private const val ERROR_TEXT = 120
        private const val VAD_ASSET = "silero_vad.onnx"
        private val LOCK = ReentrantLock()

        /** 모델을 올리는 데 1초쯤 걸리고 메모리도 꽤 쓰므로, 한 번 만든 엔진을 계속 쓴다. */
        private var cached: WakeEngine? = null

        private fun engine(context: Context, store: ModelStore): WakeEngine {
            cached?.let { return it }
            // 말소리 감지 모델은 APK에 들어 있다. 엔진이 파일 경로로 읽으므로 한 번 꺼내 둔다.
            val vad = File(context.filesDir, VAD_ASSET)
            val packaged = context.assets.open(VAD_ASSET).use { it.readBytes() }
            if (!vad.exists() || vad.length() != packaged.size.toLong()) vad.writeBytes(packaged)
            return WakeEngine(
                vad.absolutePath,
                store.path(ModelStore.ENCODER),
                store.path(ModelStore.DECODER),
                store.path(ModelStore.TOKENS),
            ).also { cached = it }
        }

        /** 모델 파일을 지우기 전에 부른다. 듣기가 모두 멈춘 뒤에 엔진을 내려놓는다. */
        fun dropEngine() {
            LOCK.lock()
            try {
                cached?.close()
                cached = null
            } finally {
                LOCK.unlock()
            }
        }

        fun modelStore(context: Context) = ModelStore(File(context.applicationContext.filesDir, "wake-model"))
    }
}
