package com.mslee.galaxyvoice.core.agent

import com.mslee.galaxyvoice.core.action.AppIndex
import com.mslee.galaxyvoice.core.screen.ScreenSnapshot
import java.time.LocalDateTime

/**
 * 음성 인식기는 가장 그럴듯한 문장 하나와 함께 다른 후보도 몇 개 준다.
 * 첫 후보가 앱 이름이나 버튼 이름을 잘못 들어 바로 실행할 수 없는데, 다른 후보 가운데 설치된 앱이나
 * 화면의 버튼과 딱 맞는 것이 있으면 그 후보를 고른다. 짧은 이름을 잘못 듣는 일을 줄인다.
 *
 * 앱 열기와 버튼 누르기로 이어지는 후보만 고른다. "그만"이나 확인 답처럼 뜻이 바뀌는 후보는 고르지 않는다.
 */
object CommandPicker {
    /**
     * @param screen 버튼 이름 후보를 볼 때만 부른다(화면 읽기를 아끼려고 한 번만, 필요할 때).
     */
    suspend fun pick(
        candidates: List<String>,
        apps: AppIndex,
        now: LocalDateTime,
        screen: suspend () -> ScreenSnapshot?,
    ): String {
        val top = candidates.firstOrNull { it.isNotBlank() } ?: return ""
        var cached: ScreenSnapshot? = null
        var read = false
        val current: suspend () -> ScreenSnapshot? = {
            if (!read) {
                read = true
                cached = screen()
            }
            cached
        }
        if (runnable(top, apps, now, current, anyFast = true)) return top
        for (alt in candidates.drop(1)) {
            if (alt.isNotBlank() && alt != top && runnable(alt, apps, now, current, anyFast = false)) return alt
        }
        return top
    }

    private suspend fun runnable(
        text: String,
        apps: AppIndex,
        now: LocalDateTime,
        screen: suspend () -> ScreenSnapshot?,
        anyFast: Boolean,
    ): Boolean {
        val command = FastCommands.stripWakeName(text)
        return when (val fast = FastCommands.parse(command, apps, now)) {
            null -> false
            is FastCommand.OpenApp -> true
            is FastCommand.TapLabel -> screen()?.findByLabel(fast.label) != null
            else -> anyFast
        }
    }
}
