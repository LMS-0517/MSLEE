package com.mslee.galaxyvoice.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.net.toUri
import android.os.BatteryManager
import android.provider.ContactsContract
import android.provider.Settings
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.view.Display
import android.view.KeyEvent
import android.provider.AlarmClock
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import com.mslee.galaxyvoice.core.action.ActionResult
import com.mslee.galaxyvoice.core.action.AppEntry
import com.mslee.galaxyvoice.core.action.Battery
import com.mslee.galaxyvoice.core.action.Contact
import com.mslee.galaxyvoice.core.action.ContactLookup
import com.mslee.galaxyvoice.core.action.DIALER_ONLY
import com.mslee.galaxyvoice.core.action.GlobalAction
import com.mslee.galaxyvoice.core.action.SettingsPage
import com.mslee.galaxyvoice.core.action.Device
import com.mslee.galaxyvoice.core.action.Direction
import com.mslee.galaxyvoice.core.action.Key
import com.mslee.galaxyvoice.core.action.Mark
import com.mslee.galaxyvoice.core.action.MediaAction
import com.mslee.galaxyvoice.core.action.VolumeChange
import com.mslee.galaxyvoice.core.screen.Bounds
import com.mslee.galaxyvoice.core.screen.Element
import com.mslee.galaxyvoice.core.screen.ScreenReader
import com.mslee.galaxyvoice.core.screen.ScreenSnapshot
import com.mslee.galaxyvoice.data.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.concurrent.thread
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

/**
 * 접근성 서비스로 실제 폰을 조작한다.
 * 누르기·입력은 먼저 요소에 직접 명령을 보내고(정확하고 화면 위 버튼에 가려지지 않는다),
 * 그게 안 되는 요소만 손가락 동작을 흉내 내어 다시 시도한다.
 */
class AndroidDevice(
    private val service: VoiceAccessibilityService,
    private val settings: AppSettings,
) : Device {
    private val reader = ScreenReader()
    private val pm get() = service.packageManager

    @Volatile private var apps: List<AppEntry> = emptyList()
    @Volatile private var appsLoadedAt = 0L
    @Volatile private var appsLoading = false

    // ── 앱 목록 ────────────────────────────────────────────────

    /** 앱 목록은 읽는 데 시간이 걸려서 미리 읽어 두고, 오래되면 뒤에서 새로 읽는다. */
    override fun installedApps(): List<AppEntry> {
        val current = apps
        if (current.isEmpty()) return loadApps()
        if (SystemClock.elapsedRealtime() - appsLoadedAt > APPS_FRESH_MS) warmUp()
        return current
    }

    fun warmUp() {
        if (appsLoading) return
        appsLoading = true
        thread(name = "gv-apps", isDaemon = true) {
            try {
                loadApps()
            } catch (e: Throwable) {
                // 다음에 다시 읽는다(여기서 난 오류가 앱 전체를 끄지 않게 Throwable까지 받는다)
            } finally {
                appsLoading = false
            }
        }
    }

    private fun loadApps(): List<AppEntry> {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val list = pm.queryIntentActivities(launcher, 0).mapNotNull { info ->
            val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
            if (pkg == service.packageName) return@mapNotNull null
            val label = info.loadLabel(pm).toString().trim()
            if (label.isEmpty()) null else AppEntry(label, pkg)
        }
        apps = list
        appsLoadedAt = SystemClock.elapsedRealtime()
        return list
    }

    private fun labelOf(packageName: String): String {
        if (packageName.isEmpty()) return "알 수 없음"
        apps.firstOrNull { it.packageName == packageName }?.let { return it.label }
        return try {
            pm.getApplicationInfo(packageName, 0).loadLabel(pm).toString()
        } catch (e: Exception) {
            packageName
        }
    }

    // ── 화면 읽기 ──────────────────────────────────────────────

    override suspend fun snapshot(): ScreenSnapshot = withContext(Dispatchers.Default) {
        val root = activeRoot() ?: return@withContext ScreenSnapshot.unreadable()
        val pkg = root.packageName?.toString().orEmpty()
        val label = labelOf(pkg)
        // 차단 앱은 화면 요소를 아예 훑지 않는다.
        if (settings.blockedApps().isBlocked(pkg, label)) return@withContext ScreenSnapshot.blocked(pkg, label)
        try {
            reader.read(AndroidUiNode(root), pkg, label, screenBounds())
        } catch (e: Exception) {
            ScreenSnapshot.unreadable(pkg, label)
        }
    }

    /** 지금 앞에 있는 앱의 패키지 이름. 알 수 없으면 빈 문자열. */
    fun foregroundPackage(): String = activeRoot()?.packageName?.toString().orEmpty()

    fun foregroundIsOwnApp(): Boolean = foregroundPackage() == service.packageName

    /** 이 앱의 화면(듣기 화면 등)이 닫히고 다른 앱이 다시 앞에 올 때까지 기다린다. */
    suspend fun awaitOtherApp(maxMillis: Long = 1500) {
        val start = SystemClock.uptimeMillis()
        while (SystemClock.uptimeMillis() - start < maxMillis) {
            val pkg = withContext(Dispatchers.Default) { foregroundPackage() }
            if (pkg.isNotEmpty() && pkg != service.packageName) return
            delay(80)
        }
    }

    /**
     * 조작할 앱의 화면. 보통은 '활성 창'이지만, 우리 떠 있는 버튼이나 화면 캡처 도구 막대·시스템 창처럼
     * 앱 위에 잠깐 떠 있는 창이 활성으로 잡힐 때가 있다. 그때는 그 아래의 진짜 앱 창을 찾는다.
     */
    private fun activeRoot(): AccessibilityNodeInfo? {
        val root = try {
            service.rootInActiveWindow
        } catch (e: Exception) {
            null
        }
        if (root != null && !passing(root.packageName?.toString())) return root
        val windows = try {
            service.windows
        } catch (e: Exception) {
            emptyList()
        }
        // 창 목록은 위에 있는 것부터 온다.
        val appWindows = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .mapNotNull { w -> w.root?.let { w to it } }
            .filter { (_, r) -> !passing(r.packageName?.toString()) }
        val chosen = appWindows.firstOrNull { it.first.isFocused } ?: appWindows.firstOrNull { it.first.isActive } ?: appWindows.firstOrNull()
        return chosen?.second ?: root
    }

    /** 앱 위에 잠깐 떠 있을 뿐 조작 대상이 아닌 창의 앱. */
    private fun passing(pkg: String?): Boolean = pkg == null || pkg == service.packageName || pkg in PASSING_PACKAGES

    /** 미디어 키는 화면과 상관없이 지금(또는 마지막으로) 재생하던 앱이 받는다. */
    override suspend fun media(action: MediaAction): ActionResult {
        val audio = service.getSystemService(AudioManager::class.java)
        val code = when (action) {
            MediaAction.PLAY -> KeyEvent.KEYCODE_MEDIA_PLAY
            MediaAction.PAUSE -> KeyEvent.KEYCODE_MEDIA_PAUSE
            MediaAction.NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT
            MediaAction.PREVIOUS -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
        }
        try {
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        } catch (e: Exception) {
            return ActionResult.fail("미디어 키를 보내지 못했습니다")
        }
        if (action == MediaAction.PAUSE) return ActionResult.OK
        // 재생·곡 넘기기는 소리가 실제로 나는지 잠깐 지켜본다(받을 앱이 없으면 아무 일도 일어나지 않는다).
        val start = SystemClock.uptimeMillis()
        while (SystemClock.uptimeMillis() - start < MEDIA_WAIT_MS) {
            if (audio.isMusicActive) return ActionResult.OK
            delay(150)
        }
        return ActionResult.fail("재생 중인 음악이 없습니다. 음악 앱에서 먼저 한 곡을 재생해 주세요")
    }

    override fun keyboardShowing(): Boolean = try {
        service.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
    } catch (e: Exception) {
        false
    }

    override fun audioPlaying(): Boolean? = try {
        service.getSystemService(AudioManager::class.java).isMusicActive
    } catch (e: Exception) {
        null
    }

    /** 화면을 찍어(우리 떠 있는 창은 감추고) 줄인 뒤 요소 번호를 그려 JPEG으로 만든다. */
    override suspend fun look(marks: List<Mark>): String? {
        // 사진에는 화면 전체가 담긴다. 화면 어디에든(분할 화면, 팝업 창 포함) 차단 앱이 보이면 찍지 않는다.
        if (blockedAppVisible()) return null
        val shot = service.overlay.hiddenForCapture { takeScreenshot() } ?: return null
        return withContext(Dispatchers.Default) {
            try {
                val hardware = shot.hardwareBuffer.use { buffer -> Bitmap.wrapHardwareBuffer(buffer, shot.colorSpace) }
                    ?: return@withContext null
                val full = hardware.copy(Bitmap.Config.ARGB_8888, false)
                hardware.recycle()
                val scale = minOf(1f, LOOK_MAX_SIDE / maxOf(full.width, full.height).toFloat())
                lastPhotoScale = scale
                val image = Bitmap.createScaledBitmap(
                    full, (full.width * scale).toInt().coerceAtLeast(1), (full.height * scale).toInt().coerceAtLeast(1), true,
                ).copy(Bitmap.Config.ARGB_8888, true)
                full.recycle()
                drawMarks(Canvas(image), marks, scale)
                val out = ByteArrayOutputStream()
                image.compress(Bitmap.CompressFormat.JPEG, LOOK_QUALITY, out)
                image.recycle()
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            } catch (e: Exception) {
                null
            }
        }
    }

    /** 마지막 사진의 축소 비율. 사진 좌표를 화면 좌표로 되돌릴 때 쓴다. */
    @Volatile
    private var lastPhotoScale = 1f

    override fun photoScale(): Float = lastPhotoScale

    override suspend fun touchAt(x: Int, y: Int): ActionResult {
        val b = screenBounds() ?: return ActionResult.fail("화면 크기를 알 수 없습니다")
        if (x < b.left || x >= b.right || y < b.top || y >= b.bottom) {
            return ActionResult.fail("그 자리는 화면 밖입니다")
        }
        // 좌표 터치는 요소를 거치지 않으므로, 그 사이 차단 앱이 앞에 나왔으면 누르지 않는다.
        if (blockedAppVisible()) return ActionResult.fail("차단한 앱이 화면에 있어 누르지 않았습니다")
        // 우리 떠 있는 버튼이 그 자리를 덮고 있으면 터치가 그쪽으로 가므로 잠깐 감춘다.
        val ok = service.overlay.hiddenForCapture { tapAt(x.toFloat(), y.toFloat(), TAP_MS) }
        return if (ok) ActionResult.OK else ActionResult.fail("터치 동작이 취소되었습니다")
    }

    private fun blockedAppVisible(): Boolean {
        val blocked = settings.blockedApps()
        val packages = HashSet<String>()
        try {
            service.rootInActiveWindow?.packageName?.let { packages += it.toString() }
            service.windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .forEach { w -> w.root?.packageName?.let { packages += it.toString() } }
        } catch (e: Exception) {
            return true // 무엇이 떠 있는지 모르면 찍지 않는다
        }
        return packages.any { blocked.isBlocked(it, labelOf(it)) }
    }

    private suspend fun takeScreenshot(): AccessibilityService.ScreenshotResult? = suspendCancellableCoroutine { cont ->
        try {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                service.mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        if (cont.isActive) cont.resume(result) else result.hardwareBuffer.close()
                    }

                    override fun onFailure(errorCode: Int) {
                        if (cont.isActive) cont.resume(null)
                    }
                },
            )
        } catch (e: Exception) {
            if (cont.isActive) cont.resume(null)
        }
    }

    /** 요소마다 빨간 테두리와 번호표를 그린다. 번호표는 상자 왼쪽 위 안쪽에 둔다. */
    private fun drawMarks(canvas: Canvas, marks: List<Mark>, scale: Float) {
        val box = Paint().apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.RED
            isAntiAlias = true
        }
        val tag = Paint().apply { color = Color.RED }
        val text = Paint().apply {
            color = Color.WHITE
            textSize = LOOK_TEXT_PX
            isFakeBoldText = true
            isAntiAlias = true
        }
        for (m in marks) {
            val r = RectF(m.bounds.left * scale, m.bounds.top * scale, m.bounds.right * scale, m.bounds.bottom * scale)
            if (r.width() < 2 || r.height() < 2) continue
            canvas.drawRect(r, box)
            val label = m.id.toString()
            val w = text.measureText(label) + 6
            val h = LOOK_TEXT_PX + 4
            canvas.drawRect(r.left, r.top, r.left + w, r.top + h, tag)
            canvas.drawText(label, r.left + 3, r.top + LOOK_TEXT_PX, text)
        }
    }

    private fun screenBounds(): Bounds? = try {
        val b = service.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        Bounds(b.left, b.top, b.right, b.bottom)
    } catch (e: Exception) {
        null
    }

    override suspend fun awaitSettle(long: Boolean) {
        val start = SystemClock.uptimeMillis()
        val min = if (long) 700L else 250L
        val max = if (long) 4000L else 2500L
        val quiet = if (long) 500L else 350L
        while (true) {
            delay(60)
            val now = SystemClock.uptimeMillis()
            val elapsed = now - start
            if (elapsed >= max) return
            if (elapsed >= min && now - service.lastUiEventAt >= quiet) return
        }
    }

    // ── 누르기·입력·넘기기 ─────────────────────────────────────

    override suspend fun tap(element: Element, touch: Boolean): ActionResult = onNode(element) { node ->
        if (!touch) {
            val target = selfOrAncestor(node) { it.isClickable }
            if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return@onNode ActionResult.OK
        }
        val r = boundsOf(node) ?: return@onNode ActionResult.fail("요소가 화면 밖에 있습니다")
        if (tapAt(r.exactCenterX(), r.exactCenterY(), TAP_MS)) ActionResult.OK else ActionResult.fail("터치 동작이 취소되었습니다")
    }

    override suspend fun longPress(element: Element): ActionResult = onNode(element) { node ->
        val target = selfOrAncestor(node) { it.isLongClickable }
        if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) return@onNode ActionResult.OK
        val r = boundsOf(node) ?: return@onNode ActionResult.fail("요소가 화면 밖에 있습니다")
        if (tapAt(r.exactCenterX(), r.exactCenterY(), LONG_PRESS_MS)) ActionResult.OK else ActionResult.fail("터치 동작이 취소되었습니다")
    }

    override suspend fun typeText(element: Element, text: String): ActionResult = onNode(element) { node ->
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return@onNode ActionResult.OK
        // 글자 넣기를 받지 않는 입력칸은 붙여넣기로 다시 시도한다(이때 클립보드 내용이 바뀐다).
        if (paste(node, text)) ActionResult.OK else ActionResult.fail("이 입력칸은 글자 입력을 받지 않습니다")
    }

    private fun paste(node: AccessibilityNodeInfo, text: String): Boolean = try {
        val clipboard = service.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("갤럭시", text))
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val length = if (node.isShowingHintText) 0 else node.text?.length ?: 0
        if (length > 0) {
            val selection = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, length)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selection)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
    } catch (e: Exception) {
        false
    }

    override suspend fun scroll(direction: Direction, element: Element?): ActionResult = withContext(Dispatchers.Default) {
        val vertical = direction == Direction.UP || direction == Direction.DOWN
        val chosen = (element?.node as? AndroidUiNode)?.info?.takeIf { refreshed(it) }
        if (element != null && chosen == null) return@withContext ActionResult.fail(GONE)

        val node = if (chosen != null) selfOrAncestor(chosen) { it.isScrollable } else findScrollable(activeRoot(), vertical)
        if (node != null) {
            val exact = when (direction) {
                Direction.DOWN -> AccessibilityAction.ACTION_SCROLL_DOWN
                Direction.UP -> AccessibilityAction.ACTION_SCROLL_UP
                Direction.RIGHT -> AccessibilityAction.ACTION_SCROLL_RIGHT
                Direction.LEFT -> AccessibilityAction.ACTION_SCROLL_LEFT
            }
            val general = if (direction == Direction.DOWN || direction == Direction.RIGHT) {
                AccessibilityAction.ACTION_SCROLL_FORWARD
            } else {
                AccessibilityAction.ACTION_SCROLL_BACKWARD
            }
            val offered = node.actionList
            val action = when {
                exact in offered -> exact
                general in offered -> general
                else -> null
            }
            if (action != null && node.performAction(action.id)) return@withContext ActionResult.OK
        }
        // 넘기기 명령을 받지 않으면 손가락으로 미는 동작을 한다. 끝에 닿아 있으면 화면은 그대로다.
        val area = node?.let { boundsOf(it) } ?: fullScreen() ?: return@withContext ActionResult.fail("화면 크기를 알 수 없습니다")
        if (swipe(area, direction)) ActionResult.OK else ActionResult.fail("넘기는 동작이 취소되었습니다")
    }

    override suspend fun press(key: Key): ActionResult = withContext(Dispatchers.Default) {
        val ok = when (key) {
            Key.BACK -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            Key.HOME -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            Key.RECENTS -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
            Key.NOTIFICATIONS -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
            Key.ENTER -> {
                val focused = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    ?: return@withContext ActionResult.fail("글자를 입력 중인 칸이 없습니다")
                if (!focused.performAction(AccessibilityAction.ACTION_IME_ENTER.id)) {
                    return@withContext ActionResult.fail("이 입력칸은 엔터를 받지 않습니다. 화면의 검색·전송 버튼을 누르세요")
                }
                true
            }
        }
        if (ok) ActionResult.OK else ActionResult.fail("시스템이 동작을 받지 않았습니다")
    }

    override suspend fun openApp(app: AppEntry): ActionResult = try {
        val intent = pm.getLaunchIntentForPackage(app.packageName)
        if (intent == null) {
            ActionResult.fail("실행 화면이 없는 앱입니다")
        } else {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            service.startActivity(intent)
            ActionResult.OK
        }
    } catch (e: Exception) {
        ActionResult.fail(e.javaClass.simpleName)
    }

    // ── 빠른 명령 ──────────────────────────────────────────────

    override suspend fun setVolume(change: VolumeChange): ActionResult = try {
        val audio = service.getSystemService(AudioManager::class.java)
        val stream = AudioManager.STREAM_MUSIC
        val ui = AudioManager.FLAG_SHOW_UI
        when (change) {
            VolumeChange.UP -> repeat(VOLUME_STEPS) { audio.adjustStreamVolume(stream, AudioManager.ADJUST_RAISE, ui) }
            VolumeChange.DOWN -> repeat(VOLUME_STEPS) { audio.adjustStreamVolume(stream, AudioManager.ADJUST_LOWER, ui) }
            VolumeChange.MUTE -> audio.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, ui)
            VolumeChange.UNMUTE -> audio.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, ui)
            VolumeChange.MAX -> audio.setStreamVolume(stream, audio.getStreamMaxVolume(stream), ui)
        }
        ActionResult.OK
    } catch (e: Exception) {
        ActionResult.fail(e.javaClass.simpleName)
    }

    override suspend fun setFlashlight(on: Boolean): ActionResult = try {
        val camera = service.getSystemService(CameraManager::class.java)
        val withFlash = camera.cameraIdList.filter {
            camera.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }
        val id = withFlash.firstOrNull {
            camera.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: withFlash.firstOrNull()
        if (id == null) {
            ActionResult.fail("손전등이 없는 기기입니다")
        } else {
            camera.setTorchMode(id, on)
            ActionResult.OK
        }
    } catch (e: Exception) {
        ActionResult.fail(e.javaClass.simpleName)
    }

    override suspend fun setAlarm(hour: Int, minute: Int): ActionResult = startClock(
        Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true),
    )

    override suspend fun setTimer(seconds: Int): ActionResult = startClock(
        Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true),
    )

    // ── v0.2.0: AI 없이 되는 명령 ─────────────────────────────

    override suspend fun openUri(uri: String, packageName: String?): ActionResult = start(
        Intent(Intent.ACTION_VIEW, uri.toUri()).apply { if (packageName != null) setPackage(packageName) },
        "열 수 있는 앱이 없습니다",
    )

    override suspend fun openSettings(page: SettingsPage): ActionResult {
        val action = when (page) {
            SettingsPage.MAIN -> Settings.ACTION_SETTINGS
            SettingsPage.WIFI -> Settings.ACTION_WIFI_SETTINGS
            SettingsPage.BLUETOOTH -> Settings.ACTION_BLUETOOTH_SETTINGS
            SettingsPage.DISPLAY -> Settings.ACTION_DISPLAY_SETTINGS
            SettingsPage.SOUND -> Settings.ACTION_SOUND_SETTINGS
            SettingsPage.BATTERY -> Intent.ACTION_POWER_USAGE_SUMMARY
            SettingsPage.LOCATION -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            SettingsPage.APPS -> Settings.ACTION_APPLICATION_SETTINGS
            SettingsPage.NOTIFICATIONS ->
                if (android.os.Build.VERSION.SDK_INT >= 33) Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS else "android.settings.NOTIFICATION_SETTINGS"
            SettingsPage.ACCESSIBILITY -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            SettingsPage.DATA -> Settings.ACTION_DATA_USAGE_SETTINGS
            SettingsPage.AIRPLANE -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
            SettingsPage.NFC -> Settings.ACTION_NFC_SETTINGS
            SettingsPage.DATE -> Settings.ACTION_DATE_SETTINGS
        }
        val r = start(Intent(action), "이 폰에는 그 설정 화면이 없습니다")
        // 기종에 따라 없는 화면이 있다. 그때는 설정 첫 화면이라도 연다.
        return if (r.ok || page == SettingsPage.MAIN) r else start(Intent(Settings.ACTION_SETTINGS), "설정을 열지 못했습니다")
    }

    override suspend fun globalAction(action: GlobalAction): ActionResult = withContext(Dispatchers.Default) {
        val id = when (action) {
            GlobalAction.QUICK_SETTINGS -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            GlobalAction.SCREENSHOT -> AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT
            GlobalAction.LOCK_SCREEN -> AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
        }
        if (service.performGlobalAction(id)) ActionResult.OK else ActionResult.fail("시스템이 동작을 받지 않았습니다")
    }

    override suspend fun findContacts(name: String): ContactLookup = withContext(Dispatchers.IO) {
        if (service.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return@withContext ContactLookup.NoPermission
        }
        val found = ArrayList<Contact>()
        try {
            val cols = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.TYPE,
                ContactsContract.CommonDataKinds.Phone.LABEL,
            )
            val like = "%" + name.trim().replace("%", "").replace("_", "") + "%"
            service.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                cols,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                arrayOf(like),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC",
            )?.use { c ->
                while (c.moveToNext() && found.size < MAX_CONTACTS) {
                    val display = c.getString(0) ?: continue
                    val number = c.getString(1) ?: continue
                    val type = ContactsContract.CommonDataKinds.Phone.getTypeLabel(service.resources, c.getInt(2), c.getString(3)).toString()
                    val dial = dialable(number)
                    if (dial.any { it.isDigit() }) found += Contact(display, dial, type)
                }
            }
        } catch (e: Exception) {
            return@withContext ContactLookup.Found(emptyList())
        }
        ContactLookup.Found(found)
    }

    override suspend fun call(number: String): ActionResult {
        val uri = Uri.fromParts("tel", number, null)
        // 짧은 번호(112·119 같은 긴급·특수 번호)는 시스템이 전화 화면으로 돌리므로 처음부터 전화 화면을 연다.
        val canCall = service.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED &&
            number.count { it.isDigit() } > 4
        if (canCall) {
            val r = start(Intent(Intent.ACTION_CALL, uri), "전화를 걸 수 없습니다")
            if (r.ok) return r
        }
        // 전화 권한이 없거나 막혔으면 번호만 채운 전화 화면을 연다(통화 버튼은 사용자가 누른다).
        val r = start(Intent(Intent.ACTION_DIAL, uri), "전화 앱이 없습니다")
        return if (r.ok) ActionResult(true, DIALER_ONLY) else r
    }

    /** 전화 걸 때 쓰는 글자만 남긴다(내선 쉼표·대기·*·#은 지키고, 띄어쓰기·괄호·하이픈은 뺀다). */
    private fun dialable(raw: String): String =
        raw.map { c -> when (c) { 'p', 'P' -> ','; 'w', 'W' -> ';'; else -> c } }
            .filter { it.isDigit() || it in "+*#,;" }
            .joinToString("")

    override suspend fun composeSms(number: String, body: String): ActionResult = start(
        Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", number, null)).putExtra("sms_body", body),
        "문자 앱이 없습니다",
    )

    override fun battery(): Battery? = try {
        val bm = service.getSystemService(BatteryManager::class.java)
        val percent = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        if (percent in 0..100) Battery(percent, bm.isCharging) else null
    } catch (e: Exception) {
        null
    }

    override fun online(): Boolean? = Net.online(service)

    private fun start(intent: Intent, missing: String): ActionResult = try {
        service.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        ActionResult.OK
    } catch (e: ActivityNotFoundException) {
        ActionResult.fail(missing)
    } catch (e: Exception) {
        ActionResult.fail(e.javaClass.simpleName)
    }

    private fun startClock(intent: Intent): ActionResult = try {
        service.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        ActionResult.OK
    } catch (e: Exception) {
        ActionResult.fail(e.javaClass.simpleName)
    }

    // ── 내부 도구 ──────────────────────────────────────────────

    /** 화면을 읽은 뒤 요소가 사라졌을 수 있으므로, 동작 직전에 요소를 새로 확인한다. */
    private suspend fun onNode(element: Element, block: suspend (AccessibilityNodeInfo) -> ActionResult): ActionResult =
        withContext(Dispatchers.Default) {
            val node = (element.node as? AndroidUiNode)?.info ?: return@withContext ActionResult.fail("조작할 수 없는 요소입니다")
            if (!refreshed(node)) return@withContext ActionResult.fail(GONE)
            try {
                block(node)
            } catch (e: IllegalStateException) {
                ActionResult.fail(GONE)
            }
        }

    private fun refreshed(node: AccessibilityNodeInfo): Boolean = try {
        node.refresh()
    } catch (e: Exception) {
        false
    }

    private fun selfOrAncestor(node: AccessibilityNodeInfo, test: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        repeat(MAX_ANCESTORS) {
            val n = current ?: return null
            if (test(n)) return n
            current = try {
                n.parent
            } catch (e: Exception) {
                null
            }
        }
        return null
    }

    /** 화면 전체를 넘길 때 쓸 스크롤 영역: 방향이 맞는 것 가운데 가장 넓은 것. */
    private fun findScrollable(root: AccessibilityNodeInfo?, vertical: Boolean): AccessibilityNodeInfo? {
        root ?: return null
        var best: AccessibilityNodeInfo? = null
        var bestArea = 0L
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var visited = 0
        val rect = Rect()
        while (stack.isNotEmpty() && visited < MAX_VISIT) {
            val n = stack.removeLast()
            visited++
            if (n.isScrollable && n.isVisibleToUser && matchesAxis(n, vertical)) {
                n.getBoundsInScreen(rect)
                val area = rect.width().toLong() * rect.height()
                if (area > bestArea) {
                    best = n
                    bestArea = area
                }
            }
            for (i in 0 until n.childCount) {
                val child = try {
                    n.getChild(i)
                } catch (e: Exception) {
                    null
                }
                if (child != null) stack.addLast(child)
            }
        }
        return best
    }

    private fun matchesAxis(node: AccessibilityNodeInfo, vertical: Boolean): Boolean {
        val actions = node.actionList
        val hasVertical = AccessibilityAction.ACTION_SCROLL_DOWN in actions || AccessibilityAction.ACTION_SCROLL_UP in actions
        val hasHorizontal = AccessibilityAction.ACTION_SCROLL_LEFT in actions || AccessibilityAction.ACTION_SCROLL_RIGHT in actions
        if (hasVertical || hasHorizontal) return if (vertical) hasVertical else hasHorizontal
        // 방향을 알려 주지 않는 영역은 이름으로 짐작한다.
        val name = node.className?.toString().orEmpty()
        val looksHorizontal = name.contains("ViewPager") || name.contains("HorizontalScrollView")
        return vertical != looksHorizontal
    }

    private fun boundsOf(node: AccessibilityNodeInfo): Rect? {
        val r = Rect()
        node.getBoundsInScreen(r)
        val screen = fullScreen()
        if (screen != null && !r.intersect(screen)) return null
        return if (r.width() <= 0 || r.height() <= 0) null else r
    }

    private fun fullScreen(): Rect? = screenBounds()?.let { Rect(it.left, it.top, it.right, it.bottom) }

    private suspend fun tapAt(x: Float, y: Float, millis: Long): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, millis)
        return dispatch(GestureDescription.Builder().addStroke(stroke).build(), RectF(x, y, x, y))
    }

    /**
     * [direction] 쪽의 내용이 보이도록 영역 안에서 민다. 손을 뗄 때 속도가 남으면 화면이 멋대로 더
     * 굴러가므로, 끝에서 잠깐 멈췄다가 뗀다.
     */
    override suspend fun glide(direction: Direction, percent: Int): ActionResult {
        val b = screenBounds() ?: return ActionResult.fail("화면 크기를 알 수 없습니다")
        val span = (percent.coerceIn(5, 80)) / 100f
        return if (swipe(Rect(b.left, b.top, b.right, b.bottom), direction, span, GLIDE_MS)) {
            ActionResult.OK
        } else {
            ActionResult.fail("터치 동작이 취소되었습니다")
        }
    }

    private suspend fun swipe(area: Rect, direction: Direction, span: Float = SWIPE_SPAN, millis: Long = SWIPE_MS): Boolean {
        val cx = area.exactCenterX()
        val cy = area.exactCenterY()
        val dx = area.width() * span / 2
        val dy = area.height() * span / 2
        val (from, to) = when (direction) {
            Direction.DOWN -> (cx to cy + dy) to (cx to cy - dy)
            Direction.UP -> (cx to cy - dy) to (cx to cy + dy)
            Direction.RIGHT -> (cx + dx to cy) to (cx - dx to cy)
            Direction.LEFT -> (cx - dx to cy) to (cx + dx to cy)
        }
        val move = Path().apply {
            moveTo(from.first, from.second)
            lineTo(to.first, to.second)
        }
        val hold = Path().apply { moveTo(to.first, to.second) }
        val first = GestureDescription.StrokeDescription(move, 0, millis, true)
        val second = first.continueStroke(hold, millis, SWIPE_HOLD_MS, false)
        val gesture = GestureDescription.Builder().addStroke(first).addStroke(second).build()
        val touched = RectF(
            minOf(from.first, to.first), minOf(from.second, to.second),
            maxOf(from.first, to.first), maxOf(from.second, to.second),
        )
        return dispatch(gesture, touched)
    }

    /** 손가락 동작을 보낸다. 떠 있는 버튼이 그 자리에 있으면 잠깐 터치가 통과하게 한다. */
    private suspend fun dispatch(gesture: GestureDescription, touched: RectF): Boolean = withContext(Dispatchers.Main) {
        service.overlay.withPassThrough(touched) {
            suspendCancellableCoroutine { cont ->
                val callback = object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                }
                val accepted = try {
                    service.dispatchGesture(gesture, callback, null)
                } catch (e: Exception) {
                    false
                }
                if (!accepted && cont.isActive) cont.resume(false)
            }
        }
    }

    private companion object {
        /** 이름으로 찾은 연락처를 이보다 많이 읽지 않는다. */
        const val MAX_CONTACTS = 20

        /** 앱 위에 잠깐 뜨는 창(화면 캡처 도구 막대, 엣지 패널). 조작할 앱으로 보지 않는다. 알림창(시스템 UI)은 읽어야 하므로 넣지 않는다. */
        val PASSING_PACKAGES = setOf(
            "com.samsung.android.app.smartcapture",
            "com.samsung.android.app.cocktailbarservice",
            "com.samsung.android.app.taskedge",
        )

        /** 화면 사진의 긴 변(픽셀). 글자가 읽힐 만큼 크면서 요금이 적게 들도록. */
        const val MEDIA_WAIT_MS = 2500L
        const val LOOK_MAX_SIDE = 1280f
        const val LOOK_QUALITY = 70
        const val LOOK_TEXT_PX = 22f
        const val GONE = "화면이 바뀌어 그 요소가 사라졌습니다"
        const val APPS_FRESH_MS = 5 * 60_000L
        const val MAX_ANCESTORS = 5
        const val MAX_VISIT = 4000
        const val TAP_MS = 60L
        const val LONG_PRESS_MS = 700L
        const val SWIPE_MS = 350L
        const val GLIDE_MS = 700L
        const val SWIPE_HOLD_MS = 150L
        const val SWIPE_SPAN = 0.5f
        const val VOLUME_STEPS = 2
    }
}
