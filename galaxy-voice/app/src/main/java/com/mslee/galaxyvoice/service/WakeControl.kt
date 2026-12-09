package com.mslee.galaxyvoice.service

import android.Manifest
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.mslee.galaxyvoice.core.voice.WakeDetector
import com.mslee.galaxyvoice.core.voice.WakeMatcher
import com.mslee.galaxyvoice.data.AppSettings
import com.mslee.galaxyvoice.voice.WakeListener
import com.mslee.galaxyvoice.voice.WakeModel
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * "갤럭시" 호출어 듣기를 언제 켜고 끌지 정한다.
 * 듣는 때: 설정에서 켰고, 모델이 준비됐고, 화면이 켜져 잠금이 풀려 있고, 대화 중이 아닐 때.
 * (대화 중에는 음성 인식이 마이크를 쓴다. 화면이 꺼지면 시스템이 마이크를 막고 배터리도 아껴야 한다.)
 */
class WakeControl(
    private val service: VoiceAccessibilityService,
    private val settings: AppSettings,
) {
    data class Heard(val text: String, val matched: Boolean, val atMillis: Long)

    // 예상하지 못한 오류가 접근성 서비스(앱 전체)를 끄지 않게 마지막에 받아 둔다.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, e -> android.util.Log.e("GalaxyWake", "처리하지 못한 오류", e) },
    )
    private val store = WakeListener.modelStore(service)

    @Volatile
    private var matcher = WakeMatcher(settings.wakeSensitivity, settings.wakeExtra)

    /** 지금 상태 한 줄(설정·시험 화면에 보여 준다). */
    var status: String = "꺼져 있음"
        private set

    /** 최근에 받아 적은 말(메모리에만 두고 저장하지 않는다). */
    val recent = ArrayDeque<Heard>()

    /** 호출어 시험 화면이 떠 있는 동안: 설정이 꺼져 있어도 듣고, 깨어나도 대화를 시작하지 않는다. */
    var testing = false
        set(value) {
            field = value
            refresh()
        }

    /** 상태나 들은 말이 바뀌면 부른다(시험 화면용). */
    var onChange: (() -> Unit)? = null

    private val listener = WakeListener(
        context = service,
        store = store,
        matcher = { matcher },
        onWake = ::woke,
        onHeard = { text, matched ->
            recent.addLast(Heard(text, matched, System.currentTimeMillis()))
            while (recent.size > MAX_RECENT) recent.removeFirst()
            onChange?.invoke()
        },
        onState = ::show,
    )

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = refresh()
    }

    init {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        // 시스템이 보내는 화면 켜짐·꺼짐 알림만 받는다.
        ContextCompat.registerReceiver(service, screen, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        scope.launch { WakeModel.state.collect { refresh() } }
        WakeModel.check(service)
    }

    /** 조건을 다시 보고 듣기를 켜거나 끈다. 설정·화면·대화 상태가 바뀔 때마다 부른다. */
    fun refresh() {
        matcher = WakeMatcher(settings.wakeSensitivity, settings.wakeExtra)
        val why = blocker()
        if (why == null) {
            if (!listener.running) listener.start()
        } else {
            listener.stop()
            show(why)
        }
    }

    fun shutdown() {
        listener.stop()
        scope.cancel()
        try {
            service.unregisterReceiver(screen)
        } catch (e: IllegalArgumentException) {
            // 이미 해제됨
        }
    }

    /** 지금 들을 수 없는 까닭. 들어도 되면 null. */
    private fun blocker(): String? = when {
        !settings.wakeWord && !testing -> "꺼져 있음"
        !store.ready -> "인식 모델이 없습니다. 설정에서 내려받아 주세요."
        service.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ->
            "마이크 권한이 없습니다."
        service.controller.busy -> "대화하는 중에는 쉬고 있습니다."
        service.getSystemService(PowerManager::class.java)?.isInteractive == false -> "화면이 꺼져 있어 쉬고 있습니다."
        service.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true -> "잠금 화면에서는 쉬고 있습니다."
        else -> null
    }

    private fun woke(wake: WakeDetector.Wake) {
        if (testing || service.controller.busy) {
            refresh()
        } else {
            service.controller.startFromWake(wake)
        }
    }

    private fun show(text: String) {
        if (status == text) return
        status = text
        onChange?.invoke()
    }

    companion object {
        private const val MAX_RECENT = 30
    }
}
