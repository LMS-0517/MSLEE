package com.mslee.galaxyvoice.data

import android.content.Context
import com.mslee.galaxyvoice.core.agent.CommandRecord
import com.mslee.galaxyvoice.core.agent.Status
import com.mslee.galaxyvoice.core.agent.TraceStep
import com.mslee.galaxyvoice.core.agent.Usage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 최근 명령 기록. 폰 안의 파일에만 저장하고, 사용자가 공유 버튼을 눌러야만 밖으로 나간다.
 * 새 기록이 맨 앞이다.
 */
class CommandLog(context: Context, private val max: Int = 30) {
    private val file = File(context.applicationContext.filesDir, "command_log.json")

    fun add(entry: LogEntry) = synchronized(LOCK) {
        val list = load()
        list.add(0, entry)
        save(list.take(max))
        revision.value += 1
    }

    fun all(): List<LogEntry> = synchronized(LOCK) { load() }

    fun clear() = synchronized(LOCK) {
        if (file.delete()) revision.value += 1
    }

    private fun load(): MutableList<LogEntry> {
        if (!file.exists()) return ArrayList()
        return try {
            val array = JSONArray(file.readText())
            MutableList(array.length()) { fromJson(array.getJSONObject(it)) }
        } catch (e: Exception) {
            ArrayList() // 파일이 깨졌으면 비운 것으로 본다
        }
    }

    private fun save(list: List<LogEntry>) {
        val array = JSONArray()
        list.forEach { array.put(toJson(it)) }
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(array.toString())
        if (!tmp.renameTo(file)) {
            file.writeText(array.toString())
            tmp.delete()
        }
    }

    private fun toJson(entry: LogEntry): JSONObject {
        val r = entry.record
        return JSONObject()
            .put("command", r.command)
            .put("kind", r.kind.name)
            .put("status", r.status.name)
            .put("spoken", r.spoken)
            .put("steps", r.steps)
            .put("in", r.usage.inputTokens)
            .put("out", r.usage.outputTokens)
            .put("cacheRead", r.usage.cacheReadTokens)
            .put("cacheWrite", r.usage.cacheWriteTokens)
            .put("startedAt", r.startedAtMillis)
            .put("duration", r.durationMillis)
            .put("error", r.error ?: JSONObject.NULL)
            .put("model", entry.model ?: JSONObject.NULL)
            .put(
                "trace",
                JSONArray().also { array ->
                    r.trace.forEach { step ->
                        array.put(
                            JSONObject()
                                .put("action", step.action)
                                .put("ok", step.ok)
                                .put("result", step.result)
                                .put("screen", step.screen ?: JSONObject.NULL),
                        )
                    }
                },
            )
    }

    private fun fromJson(o: JSONObject): LogEntry {
        val traceJson = o.optJSONArray("trace") ?: JSONArray()
        val trace = List(traceJson.length()) {
            val s = traceJson.getJSONObject(it)
            TraceStep(
                s.optString("action"),
                s.optBoolean("ok"),
                s.optString("result"),
                if (s.isNull("screen")) null else s.optString("screen"),
            )
        }
        val record = CommandRecord(
            command = o.optString("command"),
            kind = runCatching { CommandRecord.Kind.valueOf(o.optString("kind")) }.getOrDefault(CommandRecord.Kind.NONE),
            status = runCatching { Status.valueOf(o.optString("status")) }.getOrDefault(Status.ERROR),
            spoken = o.optString("spoken"),
            steps = o.optInt("steps"),
            usage = Usage(o.optLong("in"), o.optLong("out"), o.optLong("cacheRead"), o.optLong("cacheWrite")),
            trace = trace,
            startedAtMillis = o.optLong("startedAt"),
            durationMillis = o.optLong("duration"),
            error = if (o.isNull("error")) null else o.optString("error"),
        )
        return LogEntry(record, if (o.isNull("model")) null else o.optString("model"))
    }

    companion object {
        private val revision = MutableStateFlow(0L)
        val changes = revision.asStateFlow()

        /** 서비스와 화면이 같은 파일을 쓰므로 인스턴스가 아니라 전체에 하나만 둔다. */
        private val LOCK = Any()
    }
}
