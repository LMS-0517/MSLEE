package com.mslee.galaxyvoice.ui

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mslee.galaxyvoice.core.voice.WakeMatcher
import com.mslee.galaxyvoice.data.AppSettings
import com.mslee.galaxyvoice.databinding.ActivityWakeTestBinding
import com.mslee.galaxyvoice.service.VoiceAccessibilityService
import com.mslee.galaxyvoice.service.WakeControl
import com.mslee.galaxyvoice.voice.WakeListener

/**
 * 호출어 시험: 실제로 쓰는 것과 같은 듣기(접근성 서비스의 호출어 듣기)가 내 목소리를 어떻게 받아 적는지 보여 준다.
 * 이 화면이 떠 있는 동안에는 깨어나도 대화를 시작하지 않는다.
 */
class WakeTestActivity : AppCompatActivity() {
    private lateinit var binding: ActivityWakeTestBinding
    private lateinit var settings: AppSettings
    private var wake: WakeControl? = null
    private var openedAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityWakeTestBinding.inflate(layoutInflater)
        setContentView(binding.root)
        Ui.applyInsets(binding.root)
        settings = AppSettings(this)
        binding.addHeard.setOnClickListener { addHeard() }
        binding.clearExtra.setOnClickListener {
            settings.wakeExtra = emptyList()
            wake?.refresh()
            render()
        }
    }

    override fun onResume() {
        super.onResume()
        openedAt = System.currentTimeMillis()
        wake = VoiceAccessibilityService.instance?.wake?.also {
            it.onChange = ::render
            it.testing = true
        }
        render()
    }

    override fun onPause() {
        wake?.let {
            it.onChange = null
            it.testing = false
        }
        wake = null
        super.onPause()
    }

    private fun heardHere(): List<WakeControl.Heard> = wake?.recent?.filter { it.atMillis >= openedAt }.orEmpty()

    private fun render() {
        val control = wake
        binding.status.text = when {
            control == null -> "설정 > 접근성에서 ‘갤럭시’를 먼저 켜 주세요."
            !WakeListener.modelStore(this).ready -> "설정에서 인식 모델을 먼저 내려받아 주세요."
            else -> control.status
        }
        val heard = heardHere()
        binding.score.text = if (heard.isEmpty()) {
            "아직 들린 말이 없습니다."
        } else {
            "들린 말 ${heard.size}번 중 ${heard.count { it.matched }}번을 호출어로 알아들었습니다."
        }
        binding.heard.text = heard.asReversed().joinToString("\n") { (if (it.matched) "✓  " else "✗  ") + it.text }
        val extra = settings.wakeExtra
        binding.extra.text = if (extra.isEmpty()) "더한 말: 없음" else "더한 말: " + extra.joinToString(", ")
        binding.clearExtra.isEnabled = extra.isNotEmpty()
        binding.addHeard.isEnabled = heard.any { !it.matched }
    }

    /** 가장 최근에 호출어로 인정하지 않은 말의 첫 낱말을 호출어로 더한다. */
    private fun addHeard() {
        val last = heardHere().lastOrNull { !it.matched } ?: return
        val word = WakeMatcher.clean(last.text.trim().substringBefore(' '))
        if (word.length !in 2..6) {
            Ui.toast(this, "‘${last.text}’은(는) 호출어로 더하기에 맞지 않습니다. ‘갤럭시’만 한 번 불러 보세요.")
            return
        }
        MaterialAlertDialogBuilder(this)
            .setMessage("‘$word’(이)라고 들려도 호출어로 인정할까요?\n평소에 자주 쓰는 낱말이면 더하지 마세요. 그 말을 할 때마다 깨어납니다.")
            .setPositiveButton("인정") { _, _ ->
                settings.wakeExtra = settings.wakeExtra + word
                wake?.refresh()
                render()
            }
            .setNegativeButton("취소", null)
            .show()
    }
}
