package com.mslee.galaxyvoice.core.action

import com.mslee.galaxyvoice.core.screen.Element
import com.mslee.galaxyvoice.core.screen.ScreenSnapshot

enum class Key(val id: String, val label: String) {
    BACK("back", "뒤로"),
    HOME("home", "홈"),
    RECENTS("recents", "최근 앱"),
    NOTIFICATIONS("notifications", "알림창"),
    ENTER("enter", "엔터");

    companion object {
        fun of(id: String?): Key? = entries.firstOrNull { it.id == id?.trim()?.lowercase() }
    }
}

enum class Direction(val id: String, val label: String) {
    UP("up", "위로"),
    DOWN("down", "아래로"),
    LEFT("left", "왼쪽으로"),
    RIGHT("right", "오른쪽으로");

    companion object {
        fun of(id: String?): Direction? = entries.firstOrNull { it.id == id?.trim()?.lowercase() }
    }
}

enum class VolumeChange { UP, DOWN, MUTE, UNMUTE, MAX }

data class ActionResult(val ok: Boolean, val detail: String = "") {
    companion object {
        val OK = ActionResult(true)
        fun fail(detail: String) = ActionResult(false, detail)
    }
}

/**
 * 폰을 조작하는 창구. 실제 구현은 접근성 서비스(AndroidDevice)이고,
 * 테스트에서는 가짜 구현으로 바꿔 끼운다.
 */
interface Device {
    fun installedApps(): List<AppEntry>

    /** 지금 화면을 읽는다. 차단 목록 앱이면 내용을 읽지 않고 blocked 스냅샷을 돌려준다. */
    suspend fun snapshot(): ScreenSnapshot

    /** 동작 뒤 화면이 바뀌기를 기다린다. 앱을 새로 여는 경우 [long]을 켠다. */
    suspend fun awaitSettle(long: Boolean = false)

    suspend fun tap(element: Element): ActionResult
    suspend fun longPress(element: Element): ActionResult
    suspend fun typeText(element: Element, text: String): ActionResult
    suspend fun scroll(direction: Direction, element: Element?): ActionResult
    suspend fun press(key: Key): ActionResult
    suspend fun openApp(app: AppEntry): ActionResult

    suspend fun setVolume(change: VolumeChange): ActionResult
    suspend fun setFlashlight(on: Boolean): ActionResult
    suspend fun setAlarm(hour: Int, minute: Int): ActionResult
    suspend fun setTimer(seconds: Int): ActionResult
}
