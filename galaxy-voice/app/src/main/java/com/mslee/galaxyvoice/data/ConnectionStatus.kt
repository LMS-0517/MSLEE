package com.mslee.galaxyvoice.data

import android.content.Context
import androidx.core.content.edit
import com.mslee.galaxyvoice.core.agent.ConnFacts
import com.mslee.galaxyvoice.core.agent.LlmException
import com.mslee.galaxyvoice.core.agent.Redact
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * Claude 연결 결과(마지막 성공·실패 시각과 실패 종류)를 폰 안에 저장한다.
 * 키 값은 저장하지 않는다. 실패 내용에 키가 섞여 있으면 가린다.
 */
class ConnectionStatus(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("connection", Context.MODE_PRIVATE)

    /** 지금 저장된 키를 언제 저장했는지. 그 전에 시작한 요청의 결과는 지금 키의 결과로 치지 않는다. */
    val keySavedAt get() = prefs.getLong(KEY_SAVED_AT, 0)

    fun recordOk(now: Long = System.currentTimeMillis()) {
        // 명령마다 여러 번 불리므로 크게 바뀔 때만 쓴다.
        if (now - prefs.getLong(OK_AT, 0) < 5_000 && prefs.getLong(FAIL_AT, 0) < prefs.getLong(OK_AT, 0)) return
        prefs.edit { putLong(OK_AT, now) }
        changes.tryEmit(Unit)
    }

    fun recordFail(e: LlmException, now: Long = System.currentTimeMillis()) {
        prefs.edit {
            putLong(FAIL_AT, now)
            putString(FAIL_KIND, e.kind.name)
            putString(FAIL_DETAIL, Redact.secrets(e.message.orEmpty()).take(300))
        }
        changes.tryEmit(Unit)
    }

    fun recordKeyChecked(now: Long = System.currentTimeMillis()) {
        prefs.edit { putLong(KEY_CHECKED_AT, now) }
        changes.tryEmit(Unit)
    }

    /** API 키를 새로 저장하거나 지웠을 때. 그 전의 결과는 지금 키의 결과가 아니다. */
    fun keyChanged(now: Long = System.currentTimeMillis()) {
        prefs.edit { putLong(KEY_SAVED_AT, now) }
        changes.tryEmit(Unit)
    }

    val lastOkAt get() = prefs.getLong(OK_AT, 0)
    val lastFailAt get() = prefs.getLong(FAIL_AT, 0)
    val lastFailDetail: String? get() = prefs.getString(FAIL_DETAIL, null)

    fun facts(hasKey: Boolean, online: Boolean?) = ConnFacts(
        hasKey = hasKey,
        keySavedAt = prefs.getLong(KEY_SAVED_AT, 0),
        lastOkAt = lastOkAt,
        lastFailAt = lastFailAt,
        lastFailKind = prefs.getString(FAIL_KIND, null)?.let { n -> LlmException.Kind.entries.firstOrNull { it.name == n } },
        keyCheckedAt = prefs.getLong(KEY_CHECKED_AT, 0),
        online = online,
    )

    companion object {
        private const val OK_AT = "ok_at"
        private const val FAIL_AT = "fail_at"
        private const val FAIL_KIND = "fail_kind"
        private const val FAIL_DETAIL = "fail_detail"
        private const val KEY_SAVED_AT = "key_saved_at"
        private const val KEY_CHECKED_AT = "key_checked_at"

        /** 연결 결과가 바뀌면 알린다(첫 화면이 열려 있으면 바로 고친다). */
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val updates: SharedFlow<Unit> get() = changes
    }
}
