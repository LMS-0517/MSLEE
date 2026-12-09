package com.mslee.galaxyvoice.data

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 호출어용 한국어 인식 모델 파일을 폰에 내려받아 보관한다(약 72MB, 한 번만).
 * 용량이 크고 라이선스가 비상업용이라 APK와 저장소에는 넣지 않는다.
 * 받은 파일은 정해 둔 SHA-256과 같을 때만 쓴다. 끊기면 받은 데까지 이어서 받는다.
 */
class ModelStore(
    private val dir: File,
    private val base: String = BASE,
    val items: List<Item> = ITEMS,
    private val open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) {
    data class Item(val name: String, val bytes: Long, val sha256: String)

    val totalBytes: Long get() = items.sumOf { it.bytes }

    /** 모든 파일을 받아 검증까지 마쳤는지. */
    val ready: Boolean
        get() = marker().exists() && items.all { file(it.name).length() == it.bytes }

    fun path(name: String): String = file(name).absolutePath

    /** 준비되지 않은 것으로 돌린다(파일을 지우기 전에, 쓰는 쪽이 먼저 손을 떼게 한다). */
    fun invalidate() {
        marker().delete()
    }

    fun delete() {
        marker().delete()
        items.forEach {
            file(it.name).delete()
            part(it.name).delete()
        }
    }

    /**
     * 없는 파일을 내려받는다. 오래 걸리므로 화면을 그리는 스레드에서 부르지 않는다.
     * @param onProgress 지금까지 받은 양과 전체 양(바이트)
     * @param cancelled true를 돌려주면 그만둔다(받은 데까지는 남겨 두어 다음에 이어 받는다)
     * @throws IOException 받지 못했거나 받은 파일이 원본과 다를 때
     */
    fun download(onProgress: (done: Long, total: Long) -> Unit = { _, _ -> }, cancelled: () -> Boolean = { false }) {
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("모델을 둘 폴더를 만들지 못했습니다.")
        marker().delete()
        var before = 0L
        for (item in items) {
            val target = file(item.name)
            if (!(target.length() == item.bytes && sha256(target) == item.sha256)) {
                target.delete()
                fetch(item, before, onProgress, cancelled)
            }
            before += item.bytes
            onProgress(before, totalBytes)
        }
        marker().writeText(items.joinToString("\n") { "${it.sha256}  ${it.name}" })
    }

    private fun fetch(item: Item, before: Long, onProgress: (Long, Long) -> Unit, cancelled: () -> Boolean) {
        val part = part(item.name)
        if (part.length() > item.bytes) part.delete()
        var failures = 0
        while (part.length() < item.bytes) {
            if (cancelled()) throw IOException(CANCELLED)
            val had = part.length()
            try {
                pull(item, part, before, onProgress, cancelled)
                if (part.length() < item.bytes) throw IOException("모델 파일을 끝까지 받지 못했습니다(${item.name}).")
            } catch (e: IOException) {
                if (e.message == CANCELLED) throw e
                // 조금이라도 더 받았으면 이어서 받는다. 제자리걸음이 이어지면 그만둔다.
                if (part.length() > had) failures = 0 else failures++
                if (failures >= MAX_FAILURES) throw e
                Thread.sleep(RETRY_MS * failures)
            }
        }
        if (sha256(part) != item.sha256) {
            part.delete()
            throw IOException("내려받은 파일이 원본과 다릅니다(${item.name}). 다시 시도해 주세요.")
        }
        val target = file(item.name)
        target.delete()
        if (!part.renameTo(target)) throw IOException("내려받은 파일을 옮기지 못했습니다(${item.name}).")
    }

    private fun pull(item: Item, part: File, before: Long, onProgress: (Long, Long) -> Unit, cancelled: () -> Boolean) {
        val from = part.length()
        val connection = open(URL(base + item.name))
        try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.instanceFollowRedirects = true
            if (from > 0) connection.setRequestProperty("Range", "bytes=$from-")
            val code = connection.responseCode
            val resumed = code == HttpURLConnection.HTTP_PARTIAL
            if (code != HttpURLConnection.HTTP_OK && !resumed) throw IOException("모델을 내려받지 못했습니다(응답 $code).")
            RandomAccessFile(part, "rw").use { out ->
                // 서버가 이어 받기를 받아 주지 않으면 처음부터 다시 쓴다.
                if (resumed) out.seek(from) else out.setLength(0)
                var done = if (resumed) from else 0L
                connection.inputStream.use { input ->
                    val buffer = ByteArray(BUFFER)
                    while (true) {
                        if (cancelled()) throw IOException(CANCELLED)
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (done + n > item.bytes) throw IOException("내려받은 파일이 원본보다 큽니다(${item.name}).")
                        out.write(buffer, 0, n)
                        done += n
                        onProgress(before + done, totalBytes)
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun file(name: String) = File(dir, name)
    private fun part(name: String) = File(dir, "$name.part")
    private fun marker() = File(dir, "verified.txt")

    companion object {
        const val CANCELLED = "내려받기를 멈췄습니다."

        /** sherpa-onnx가 변환해 올려 둔 Moonshine tiny 한국어 모델(Moonshine Community License, 비상업용). */
        const val BASE = "https://huggingface.co/csukuangfj2/sherpa-onnx-moonshine-tiny-ko-quantized-2026-02-27/resolve/main/"
        const val ENCODER = "encoder_model.ort"
        const val DECODER = "decoder_model_merged.ort"
        const val TOKENS = "tokens.txt"
        val ITEMS = listOf(
            Item(TOKENS, 549_350, "2870d843e14c1e187bf1913a521562a63b53933814bd7f2145120468f494a049"),
            Item(ENCODER, 13_238_176, "947260d46252f48eada86a34986b3f70c01d68a343959949a77375b94debd055"),
            Item(DECODER, 58_327_336, "95aa9f2e764b80625d2889d6ec9f05c965808e540ac50c16abd10c7ea33fe44b"),
        )
        private const val TIMEOUT_MS = 20_000
        private const val BUFFER = 64 * 1024
        private const val MAX_FAILURES = 4
        private const val RETRY_MS = 1500L

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(BUFFER)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
