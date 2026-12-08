package com.mslee.galaxyvoice.voice

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import com.mslee.galaxyvoice.core.voice.WakeDetector

/**
 * 호출어를 알아듣는 데 쓰는 두 모델을 폰 안에서 돌린다(sherpa-onnx). 소리는 폰 밖으로 나가지 않는다.
 *  - 말소리 감지(Silero VAD): 지금 사람이 말하는 중인지 알려 준다. 가볍다.
 *  - 한국어 받아쓰기(Moonshine tiny): 말이 들렸을 때만 돈다.
 * 한 번에 한 스레드에서만 쓴다.
 */
class WakeEngine(vadModel: String, encoder: String, decoder: String, tokens: String, threads: Int = 2) : AutoCloseable {
    private val vad = Vad(
        config = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = vadModel,
                threshold = SPEECH_PROBABILITY,
                // 말이 끝났는지는 WakeDetector가 따로 센다. 여기서는 짧게만 둔다.
                minSilenceDuration = 0.1f,
                minSpeechDuration = 0.2f,
                windowSize = WakeDetector.FRAME,
                maxSpeechDuration = 30f,
            ),
            sampleRate = WakeDetector.SAMPLE_RATE,
            numThreads = 1,
        ),
    )
    private val recognizer = OfflineRecognizer(
        config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = WakeDetector.SAMPLE_RATE, featureDim = 80),
            modelConfig = OfflineModelConfig(
                moonshine = OfflineMoonshineModelConfig(encoder = encoder, mergedDecoder = decoder),
                tokens = tokens,
                numThreads = threads,
            ),
        ),
    )

    /**
     * 소리 조각([WakeDetector.FRAME]개 표본, -1..1)을 차례로 넣는다. 지금 사람이 말하는 중이면 true.
     * 말이 0.2초쯤 이어져야 true가 되므로, 말의 첫머리는 [WakeDetector]가 앞 소리를 붙여서 살린다.
     */
    fun speech(frame: FloatArray): Boolean {
        vad.acceptWaveform(frame)
        // 감지기가 잘라 모아 둔 말 덩어리는 쓰지 않는다. 쌓이지 않게 비운다.
        while (!vad.empty()) vad.pop()
        return vad.isSpeechDetected()
    }

    /** 소리(16kHz, -1..1)를 한국어 글로 받아 적는다. */
    fun transcribe(samples: FloatArray): String {
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(samples, WakeDetector.SAMPLE_RATE)
            recognizer.decode(stream)
            return recognizer.getResult(stream).text
        } finally {
            stream.release()
        }
    }

    /** 말소리 감지기의 기억을 지운다(듣기를 다시 시작할 때). */
    fun reset() = vad.reset()

    override fun close() {
        vad.release()
        recognizer.release()
    }

    companion object {
        private const val SPEECH_PROBABILITY = 0.5f
    }
}
