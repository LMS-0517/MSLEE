package com.mslee.galaxyvoice.data

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/**
 * 앱이 왜 꺼졌는지 남긴다. 안드로이드 11부터 시스템이 앱 프로세스가 끝난 이유(오류, 메모리 부족,
 * 응답 없음, 절전 기능의 강제 종료 등)를 기억하므로, 다음에 켜질 때 그것을 읽어 기록해 둔다.
 * 사용자는 첫 화면에서 보고 공유할 수 있다.
 */
object ExitLog {
    /** 기록 한 건. */
    data class Entry(val atMillis: Long, val reason: Int, val label: String, val unexpected: Boolean, val text: String)

    private const val PREFS = "exit_log"
    private const val SEEN_AT = "seen_at"
    private const val ACK_AT = "ack_at"
    private const val FILE = "exits.txt"
    private const val CRASH_FILE = "last-crash.txt"
    private const val SEP = "\n=====\n"
    private const val KEEP = 10
    private const val TRACE_CHARS = 4000
    private const val CRASH_CHARS = 6000
    private const val DAY_MS = 24 * 60 * 60 * 1000L

    /** 같은 이유로 하루에 이만큼 꺼지면 호출어 듣기를 끈다(호출어 엔진이 가장 무겁고, 네이티브 코드라 오류 시 앱째 꺼진다). */
    private const val WAKE_OFF_AFTER = 2

    /**
     * 처리하지 못한 오류로 앱이 죽기 직전에 그 내용을 파일로 남긴다. 다음에 켜질 때 종료 이유와 함께 기록된다.
     * 원래의 처리(시스템 오류 처리)는 그대로 이어서 부른다.
     */
    fun installCrashRecorder(context: Context) {
        val dir = context.applicationContext.filesDir
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val sw = StringWriter()
                error.printStackTrace(PrintWriter(sw))
                File(dir, CRASH_FILE).writeText(
                    "시각: ${System.currentTimeMillis()}\n스레드: ${thread.name}\n" + sw.toString().take(CRASH_CHARS),
                )
            } catch (_: Throwable) {
                // 기록을 못 남겨도 원래 처리는 해야 한다
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /**
     * 시스템이 기억하는 종료 이유 중 아직 기록하지 않은 것을 기록에 더한다.
     * 하루에 여러 번 네이티브 오류나 메모리 부족으로 꺼졌고 호출어가 켜져 있으면 호출어를 끈다.
     * @return 호출어를 껐으면 true(서비스가 설정을 다시 읽어야 한다).
     */
    @Synchronized
    fun collect(context: Context, settings: AppSettings): Boolean {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val seen = prefs.getLong(SEEN_AT, 0L)
        val infos = try {
            app.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(app.packageName, 0, KEEP)
        } catch (e: Exception) {
            return false
        }
        val fresh = infos.filter { it.timestamp > seen }.sortedBy { it.timestamp }
        if (fresh.isEmpty()) return false
        val crashFile = File(app.filesDir, CRASH_FILE)
        val added = fresh.map { info ->
            val crash = if (info.reason == ApplicationExitInfo.REASON_CRASH && crashFile.exists()) {
                runCatching { crashFile.readText() }.getOrNull().also { crashFile.delete() }
            } else {
                null
            }
            entryOf(info, crash)
        }
        var all = read(app) + added
        var wakeOff = false
        val now = System.currentTimeMillis()
        val heavy = all.count {
            now - it.atMillis < DAY_MS &&
                (it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE || it.reason == ApplicationExitInfo.REASON_LOW_MEMORY)
        }
        if (settings.wakeWord && heavy >= WAKE_OFF_AFTER && added.any { it.unexpected }) {
            settings.wakeWord = false
            wakeOff = true
            all = all + Entry(
                now, -1, "호출어 자동으로 끔", true,
                "하루 동안 네이티브 오류나 메모리 부족으로 $heavy 번 꺼져서, 가장 무거운 호출어 듣기를 껐습니다. " +
                    "설정에서 다시 켤 수 있습니다. 다시 켠 뒤에도 꺼지면 이 기록을 공유해 주세요.",
            )
        }
        write(app, all.takeLast(KEEP))
        prefs.edit().putLong(SEEN_AT, fresh.maxOf { it.timestamp }).apply()
        return wakeOff
    }

    /** 아직 사용자가 확인하지 않은, 뜻밖의 종료 기록. */
    fun unacknowledged(context: Context): List<Entry> {
        val ack = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(ACK_AT, 0L)
        return read(context).filter { it.unexpected && it.atMillis > ack }
    }

    fun acknowledge(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putLong(ACK_AT, System.currentTimeMillis()).apply()
    }

    /** 공유용 전체 글. */
    fun shareText(context: Context): String = read(context).asReversed().joinToString("\n\n") { e ->
        "[${LogText.time(e.atMillis)}] ${e.label}\n${e.text}"
    }.ifEmpty { "종료 기록이 없습니다." }

    private fun entryOf(info: ApplicationExitInfo, crash: String?): Entry {
        val (label, unexpected) = reasonLabel(info.reason)
        val text = buildString {
            append("이유 코드: ").append(info.reason)
            append(" · 상태: ").append(info.status)
            append(" · 중요도: ").append(info.importance)
            append(" · 메모리: PSS ").append(info.pss / 1024).append("MB, RSS ").append(info.rss / 1024).append("MB")
            info.description?.takeIf { it.isNotBlank() }?.let { append("\n설명: ").append(it) }
            if (crash != null) append("\n\n[오류 내용]\n").append(crash)
            if (info.reason == ApplicationExitInfo.REASON_ANR) {
                trace(info)?.let { append("\n\n[응답 없음 당시 상태]\n").append(it) }
            }
        }
        return Entry(info.timestamp, info.reason, label, unexpected, text)
    }

    private fun trace(info: ApplicationExitInfo): String? = try {
        // readNBytes는 안드로이드 13부터 있으므로 직접 읽는다.
        info.traceInputStream?.use { input ->
            val buf = ByteArray(TRACE_CHARS)
            var n = 0
            while (n < buf.size) {
                val r = input.read(buf, n, buf.size - n)
                if (r < 0) break
                n += r
            }
            String(buf, 0, n, Charsets.UTF_8)
        }
    } catch (e: Exception) {
        null
    }

    /** 이유 코드 → (사람이 읽는 이름, 뜻밖의 종료인지). 새 안드로이드의 코드는 숫자로 쓴다. */
    fun reasonLabel(reason: Int): Pair<String, Boolean> = when (reason) {
        ApplicationExitInfo.REASON_CRASH -> "앱 오류로 꺼짐" to true
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "앱 오류로 꺼짐(네이티브)" to true
        ApplicationExitInfo.REASON_ANR -> "응답 없음으로 꺼짐" to true
        ApplicationExitInfo.REASON_LOW_MEMORY -> "메모리 부족으로 꺼짐" to true
        ApplicationExitInfo.REASON_SIGNALED -> "시스템이 강제로 끔" to true
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "자원을 너무 써서 꺼짐" to true
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "시작하다 실패" to true
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "연결된 앱이 꺼져서 함께 꺼짐" to true
        ApplicationExitInfo.REASON_OTHER -> "시스템이 끔(절전 기능 등)" to true
        14 -> "시스템이 얼려 둠" to true // REASON_FREEZER (Android 13)
        ApplicationExitInfo.REASON_UNKNOWN -> "알 수 없는 이유로 꺼짐" to true
        ApplicationExitInfo.REASON_EXIT_SELF -> "앱이 스스로 끝냄" to false
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "권한이 바뀌어 다시 시작" to false
        ApplicationExitInfo.REASON_USER_REQUESTED -> "사용자가 강제 중지" to false
        ApplicationExitInfo.REASON_USER_STOPPED -> "사용자가 멈춤" to false
        15 -> "앱 상태 변경(사용 안 함 등)" to false // REASON_PACKAGE_STATE_CHANGE (Android 14)
        16 -> "앱 업데이트" to false // REASON_PACKAGE_UPDATED (Android 14)
        else -> "꺼짐(이유 코드 $reason)" to true
    }

    private fun read(context: Context): List<Entry> {
        val f = File(context.applicationContext.filesDir, FILE)
        if (!f.exists()) return emptyList()
        return try {
            f.readText().split(SEP).mapNotNull { block ->
                val lines = block.split('\n', limit = 5)
                if (lines.size < 5) return@mapNotNull null
                Entry(lines[0].toLong(), lines[1].toInt(), lines[2], lines[3] == "1", lines[4])
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun write(context: Context, entries: List<Entry>) {
        val text = entries.joinToString(SEP) { e ->
            "${e.atMillis}\n${e.reason}\n${e.label}\n${if (e.unexpected) 1 else 0}\n${e.text.replace(SEP, "\n")}"
        }
        try {
            File(context.applicationContext.filesDir, FILE).writeText(text)
        } catch (_: Exception) {
            // 기록을 못 남겨도 앱 동작에는 지장이 없다
        }
    }
}
