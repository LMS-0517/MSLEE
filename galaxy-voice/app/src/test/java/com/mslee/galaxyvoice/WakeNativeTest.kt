package com.mslee.galaxyvoice

import com.mslee.galaxyvoice.core.voice.WakeDetector
import com.mslee.galaxyvoice.core.voice.WakeMatcher
import com.mslee.galaxyvoice.core.voice.WakeSensitivity
import com.mslee.galaxyvoice.voice.WakeEngine
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 호출어 엔진을 진짜 모델로 돌려 보는 시험. 평소에는 건너뛴다(모델과 PC용 네이티브 라이브러리가 필요하다).
 *
 * 돌리는 법:
 *   GV_WAKE_NATIVE=<libsherpa-onnx-jni.so가 있는 폴더> GV_WAKE_DATA=<자료 폴더> gradle :app:testDebugUnitTest --tests '*WakeNativeTest*'
 * 자료 폴더: silero_vad.onnx, model/(encoder_model.ort, decoder_model_merged.ort, tokens.txt),
 *   wav/(16kHz 모노 16비트. 이름이 pos로 시작하면 "갤럭시"로 시작하는 말, neg·mid면 깨어나면 안 되는 말)
 */
class WakeNativeTest {
    @Test
    fun `진짜 모델로 호출어를 가려낸다`() {
        val data = System.getenv("GV_WAKE_DATA")
        assumeTrue("GV_WAKE_DATA가 없어 건너뜀", data != null && System.getenv("GV_WAKE_NATIVE") != null)
        val dir = File(data!!)
        val model = File(dir, "model")
        val engine = WakeEngine(
            File(dir, "silero_vad.onnx").path,
            File(model, "encoder_model.ort").path,
            File(model, "decoder_model_merged.ort").path,
            File(model, "tokens.txt").path,
        )
        val sensitivity = System.getenv("GV_WAKE_SENSITIVITY")?.let(WakeSensitivity::valueOf) ?: WakeSensitivity.NORMAL
        val matcher = WakeMatcher(sensitivity)
        val heard = ArrayList<String>()
        var decodeNanos = 0L
        var decodes = 0
        val detector = WakeDetector(
            transcribe = { samples ->
                val t = System.nanoTime()
                engine.transcribe(samples).also {
                    decodeNanos += System.nanoTime() - t
                    decodes++
                }
            },
            matcher = { matcher },
            onHeard = { text, _ -> heard += text },
        )
        val report = StringBuilder()
        val counts = HashMap<String, IntArray>()
        val quiet = FloatArray(WakeDetector.FRAME)
        val files = File(dir, "wav").listFiles { f -> f.name.endsWith(".wav") }!!.sortedBy { it.name }
        var vadNanos = 0L
        var frames = 0
        for (file in files) {
            val samples = readWav(file)
            heard.clear()
            detector.reset()
            engine.reset()
            var wake: WakeDetector.Wake? = null
            fun feed(frame: FloatArray) {
                val t = System.nanoTime()
                val speech = engine.speech(frame)
                vadNanos += System.nanoTime() - t
                frames++
                detector.feed(frame, speech)?.let { if (wake == null) wake = it }
            }
            repeat(30) { feed(quiet) }
            var at = 0
            while (at + WakeDetector.FRAME <= samples.size) {
                feed(samples.copyOfRange(at, at + WakeDetector.FRAME))
                at += WakeDetector.FRAME
            }
            repeat(40) { feed(quiet) }
            val kind = file.name.take(3)
            val count = counts.getOrPut(kind) { IntArray(2) }
            count[1]++
            if (wake != null) count[0]++
            report.append(file.name).append('\t').append(if (wake != null) "WAKE" else "-").append('\t')
                .append(wake?.rest ?: "").append('\t').append(heard.joinToString(" | ")).append('\n')
        }
        engine.close()
        val summary = counts.toSortedMap().map { (k, v) -> "$k ${v[0]}/${v[1]}" }.joinToString(", ") +
            " · 받아쓰기 ${decodes}번 평균 ${decodeNanos / 1_000_000 / decodes.coerceAtLeast(1)}ms" +
            " · 말소리 감지 조각당 ${vadNanos / 1000 / frames.coerceAtLeast(1)}µs"
        File(dir, "report-${sensitivity.name}.tsv").writeText("$summary\n$report")
        println(summary)
        val pos = counts["pos"] ?: IntArray(2)
        val wrong = (counts["neg"]?.get(0) ?: 0)
        assertTrue("호출어 인식이 너무 낮다: $summary", pos[1] == 0 || pos[0] * 100 >= pos[1] * 80)
        assertTrue("엉뚱한 말에 깨어난다: $summary", wrong * 100 <= (counts["neg"]?.get(1) ?: 0) * 2)
    }

    /** 16kHz 모노 16비트 WAV의 표본을 -1..1로 읽는다. */
    private fun readWav(file: File): FloatArray {
        val bytes = file.readBytes()
        var at = 12
        while (at + 8 <= bytes.size) {
            val id = String(bytes, at, 4, Charsets.US_ASCII)
            val size = ByteBuffer.wrap(bytes, at + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (id == "data") {
                val n = minOf(size, bytes.size - at - 8) / 2
                val buffer = ByteBuffer.wrap(bytes, at + 8, n * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                return FloatArray(n) { buffer.get(it) / 32768f }
            }
            at += 8 + size + (size and 1)
        }
        error("WAV 자료를 찾지 못함: ${file.name}")
    }
}
