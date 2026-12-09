package com.mslee.galaxyvoice.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import com.mslee.galaxyvoice.data.AppSettings
import com.mslee.galaxyvoice.data.ExitLog
import kotlin.concurrent.thread

/**
 * 앱의 중심. 접근성 서비스 하나가 화면 읽기, 대신 누르기·입력하기, 화면 위 버튼·상태창을 모두 맡는다.
 * 사용자가 설정 > 접근성에서 직접 켜야 동작한다.
 */
class VoiceAccessibilityService : AccessibilityService() {
    lateinit var settings: AppSettings
        private set
    lateinit var device: AndroidDevice
        private set
    lateinit var overlay: OverlayController
        private set
    lateinit var controller: VoiceController
        private set

    /** "갤럭시" 호출어 듣기. 서비스가 다 켜지기 전에는 null. */
    var wake: WakeControl? = null
        private set

    /** 다른 앱 화면에 마지막으로 변화가 있었던 시각(화면이 잠잠해졌는지 판단하는 데 쓴다). */
    @Volatile
    var lastUiEventAt: Long = 0L
        private set

    private var started = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        settings = AppSettings(this)
        device = AndroidDevice(this, settings)
        overlay = OverlayController(this, settings)
        controller = VoiceController(this, settings)
        overlay.onBubbleTap = { controller.toggle() }
        wake = WakeControl(this, settings)
        started = true
        applySettings()
        device.warmUp()
        instance = this
        // 지난번에 왜 꺼졌는지 기록한다. 같은 이유로 자꾸 꺼지면 호출어를 꺼 앱이 다시 꺼지지 않게 한다.
        thread(name = "gv-exits", isDaemon = true) {
            val wakeOff = try {
                ExitLog.collect(this, settings)
            } catch (_: Throwable) {
                false
            }
            if (wakeOff) mainExecutor.execute { applySettings() }
        }
    }

    /** 설정 화면에서 값을 바꾼 뒤 부른다. */
    fun applySettings() {
        if (!started) return
        if (settings.showBubble) overlay.showBubble() else overlay.hideBubble()
        wake?.refresh()
        try {
            val info = serviceInfo ?: return
            val hidden = AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            info.flags = if (settings.includeHidden) info.flags or hidden else info.flags and hidden.inv()
            serviceInfo = info
        } catch (e: Exception) {
            // 설정을 못 바꿔도 기본 동작에는 지장이 없다
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 우리 상태창이 바뀐 것은 다른 앱 화면의 변화가 아니다.
        if (event == null || event.packageName?.toString() == packageName) return
        lastUiEventAt = SystemClock.uptimeMillis()
    }

    override fun onInterrupt() = Unit

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (started) overlay.onScreenChanged()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        shutdown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun shutdown() {
        if (instance === this) instance = null
        if (!started) return
        started = false
        wake?.shutdown()
        wake = null
        controller.shutdown()
        overlay.destroy()
    }

    companion object {
        /** 켜져 있는 서비스. 꺼져 있으면 null. */
        @Volatile
        var instance: VoiceAccessibilityService? = null
            private set

        /** 설정에서 켜 두었는지(서비스가 아직 연결되지 않았더라도). */
        fun isEnabledInSettings(context: Context): Boolean {
            val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                ?: return false
            val me = ComponentName(context, VoiceAccessibilityService::class.java)
            return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
        }
    }
}
