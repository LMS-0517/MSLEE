package com.mslee.galaxyvoice.core.action

import com.mslee.galaxyvoice.core.screen.Bounds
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

/** 재생 중인 음악·영상 앱에 보내는 미디어 키(이어폰 버튼과 같다). 화면에서 버튼을 찾지 않아도 된다. */
enum class MediaAction(val id: String, val label: String) {
    PLAY("play", "재생"),
    PAUSE("pause", "일시정지"),
    NEXT("next", "다음 곡"),
    PREVIOUS("previous", "이전 곡");

    companion object {
        fun of(id: String?): MediaAction? = entries.firstOrNull { it.id == id?.trim()?.lowercase() }
    }
}

/** 말로 여는 설정 화면. */
enum class SettingsPage(val label: String) {
    MAIN("설정"),
    WIFI("와이파이 설정"),
    BLUETOOTH("블루투스 설정"),
    DISPLAY("디스플레이 설정"),
    SOUND("소리 설정"),
    BATTERY("배터리 설정"),
    LOCATION("위치 설정"),
    APPS("애플리케이션 설정"),
    NOTIFICATIONS("알림 설정"),
    ACCESSIBILITY("접근성 설정"),
    DATA("모바일 데이터 설정"),
    AIRPLANE("비행기 모드 설정"),
    NFC("NFC 설정"),
    DATE("날짜와 시간 설정"),
}

/** 시스템 전체 동작(화면 요소와 상관없음). */
enum class GlobalAction(val label: String) {
    QUICK_SETTINGS("빠른 설정창"),
    SCREENSHOT("화면 캡처"),
    LOCK_SCREEN("화면 잠금"),
}

/** 연락처 한 사람의 전화번호 하나. */
data class Contact(val name: String, val number: String, val type: String = "")

sealed interface ContactLookup {
    /** 연락처 권한이 없어 찾을 수 없다. */
    data object NoPermission : ContactLookup
    data class Found(val contacts: List<Contact>) : ContactLookup
}

/** 배터리 상태. */
data class Battery(val percent: Int, val charging: Boolean)

/** 화면 사진에 번호를 표시할 자리. */
data class Mark(val id: Int, val bounds: Bounds)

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

    /**
     * 요소를 누른다. 보통은 접근성 '클릭'을 보내고, [touch]가 참이면 그 자리를 손가락처럼 직접 터치한다.
     * 클릭을 받았다고 답하고도 아무 일도 하지 않는 앱(직접 그린 화면, 웹 화면)에서 다시 시도할 때 쓴다.
     */
    suspend fun tap(element: Element, touch: Boolean = false): ActionResult
    suspend fun longPress(element: Element): ActionResult
    suspend fun typeText(element: Element, text: String): ActionResult
    suspend fun scroll(direction: Direction, element: Element?): ActionResult
    suspend fun press(key: Key): ActionResult

    /**
     * 화면 한가운데를 손가락으로 천천히 밀어 [direction] 쪽 내용을 [percent]%만큼 보이게 한다.
     * 화면 요소를 읽지 않으므로 읽을 수 없는 화면에서도 된다(자동 스크롤용).
     */
    suspend fun glide(direction: Direction, percent: Int): ActionResult = scroll(direction, null)
    suspend fun openApp(app: AppEntry): ActionResult

    suspend fun setVolume(change: VolumeChange): ActionResult
    suspend fun setFlashlight(on: Boolean): ActionResult
    suspend fun setAlarm(hour: Int, minute: Int): ActionResult
    suspend fun setTimer(seconds: Int): ActionResult

    /**
     * 지금 화면을 사진으로 찍고 [marks] 자리에 요소 번호를 그려 JPEG(base64)로 돌려준다.
     * 찍을 수 없으면(보안 화면, 지원하지 않는 폰) null.
     */
    suspend fun look(marks: List<Mark>): String? = null

    /** 마지막 [look] 사진이 실제 화면보다 몇 배로 줄었는지(사진 좌표 = 화면 좌표 × 이 값). */
    fun photoScale(): Float = 1f

    /**
     * 화면의 (x, y) 픽셀 자리를 손가락처럼 직접 한 번 터치한다. 화면 요소로 잡히지 않는 것
     * (웹 화면에 그려진 팝업의 닫기 ✕ 등)을 사진을 보고 누를 때 쓴다.
     */
    suspend fun touchAt(x: Int, y: Int): ActionResult = ActionResult.fail("이 폰에서는 좌표로 터치할 수 없습니다")

    /** 미디어 키를 보낸다. 재생을 시켰는데 소리가 나지 않으면 실패로 돌려준다. */
    suspend fun media(action: MediaAction): ActionResult = ActionResult.fail("이 폰에서는 미디어 키를 보낼 수 없습니다")

    /** 주소(nmap://, https:// 등)를 연다. [packageName]이 있으면 그 앱으로만 연다. 열 앱이 없으면 실패. */
    suspend fun openUri(uri: String, packageName: String? = null): ActionResult = ActionResult.fail("이 폰에서는 주소를 열 수 없습니다")

    suspend fun openSettings(page: SettingsPage): ActionResult = ActionResult.fail("이 폰에서는 설정 화면을 열 수 없습니다")

    suspend fun globalAction(action: GlobalAction): ActionResult = ActionResult.fail("이 폰에서는 ${action.label}을(를) 할 수 없습니다")

    /** 연락처에서 이름으로 사람을 찾는다. 폰 안에서만 찾고 어디로도 보내지 않는다. */
    suspend fun findContacts(name: String): ContactLookup = ContactLookup.NoPermission

    /**
     * 전화를 건다. 전화 권한이 있으면 바로 걸고, 없으면 번호를 채운 전화 화면만 연다(통화 버튼은 사용자가 누른다).
     * 반드시 사용자 확인을 받은 뒤에만 부른다. [ActionResult.detail]이 [DIALER_ONLY]면 전화 화면만 연 것이다.
     */
    suspend fun call(number: String): ActionResult = ActionResult.fail("이 폰에서는 전화를 걸 수 없습니다")

    /** 받는 사람과 내용을 채운 문자 작성 화면을 연다. 보내지는 않는다(보내기는 사용자가 누른다). */
    suspend fun composeSms(number: String, body: String): ActionResult = ActionResult.fail("이 폰에서는 문자 화면을 열 수 없습니다")

    fun battery(): Battery? = null

    /** 지금 인터넷에 연결되어 있는지. 알 수 없으면 null. */
    fun online(): Boolean? = null

    /** 화면에 키보드가 올라와 있는지(사용자가 글자를 치는 중인지). */
    fun keyboardShowing(): Boolean = false

    /** 폰에서 음악·영상 소리가 재생 중인지. 알 수 없으면 null. */
    fun audioPlaying(): Boolean? = null
}

/** [Device.call]이 전화 권한이 없어 번호만 채운 전화 화면을 열었을 때의 detail. */
const val DIALER_ONLY = "dialer"
