package com.mslee.galaxyvoice.ui

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mslee.galaxyvoice.BuildConfig
import com.mslee.galaxyvoice.R
import com.mslee.galaxyvoice.agent.ClaudeLlmClient
import com.mslee.galaxyvoice.data.AppSettings
import com.mslee.galaxyvoice.data.MicPath
import com.mslee.galaxyvoice.data.SecureStore
import com.mslee.galaxyvoice.databinding.ActivitySettingsBinding
import com.mslee.galaxyvoice.service.VoiceAccessibilityService

/** 설정: API 키, 모델, 마이크 방식, 동작 옵션, 조작하지 않을 앱. '저장'을 눌러야 반영된다(API 키는 바로 저장). */
class SettingsActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySettingsBinding
    private lateinit var settings: AppSettings
    private lateinit var secure: SecureStore

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        Ui.applyInsets(binding.root)
        settings = AppSettings(this)
        secure = SecureStore(this)

        if (savedInstanceState == null) load()
        showKey()
        binding.version.text = "버전 ${BuildConfig.VERSION_NAME}"

        binding.keyEdit.setOnClickListener { Ui.askApiKey(this, secure) { showKey() } }
        binding.keyDelete.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setMessage("저장된 API 키를 이 폰에서 지울까요?")
                .setPositiveButton("지우기") { _, _ ->
                    secure.clearApiKey()
                    showKey()
                }
                .setNegativeButton("취소", null)
                .show()
        }
        binding.save.setOnClickListener {
            save()
            Ui.toast(this, "저장했습니다.")
            finish()
        }
    }

    private fun showKey() {
        binding.keyStatus.text = if (secure.hasApiKey) {
            "저장됨 (${secure.apiKeyHint() ?: "읽을 수 없음 — 다시 입력해 주세요"}). 이 폰에만 암호화해 보관합니다."
        } else {
            "아직 없습니다. Claude Console에서 만든 키를 입력해 주세요."
        }
    }

    private fun load() {
        binding.modelGroup.check(
            when (settings.model) {
                ClaudeLlmClient.MODEL_SONNET -> R.id.modelSonnet
                ClaudeLlmClient.MODEL_HAIKU -> R.id.modelHaiku
                else -> R.id.modelOpus
            },
        )
        binding.micGroup.check(
            when (settings.micPath) {
                MicPath.DIRECT -> R.id.micDirect
                MicPath.ACTIVITY -> R.id.micActivity
                MicPath.AUTO -> R.id.micAuto
            },
        )
        binding.micNote.text = if (settings.directMicFailed) {
            "자동: 이 폰은 ‘듣기 화면’ 방식으로 듣고 있습니다. 설치 점검의 마이크 시험을 다시 하면 새로 판단합니다."
        } else {
            "자동: ‘바로 듣기’를 쓰고, 안 들리면 ‘듣기 화면’으로 바꿉니다."
        }
        binding.switchBubble.isChecked = settings.showBubble
        binding.switchSpeak.isChecked = settings.speak
        binding.switchFollowUp.isChecked = settings.followUp
        binding.switchBargeIn.isChecked = settings.bargeIn
        binding.switchHidden.isChecked = settings.includeHidden
        binding.maxSteps.setText(settings.maxSteps.toString())
        binding.extraBlocked.setText(settings.extraBlocked.joinToString("\n"))
        binding.allowed.setText(settings.allowed.joinToString("\n"))
    }

    private fun save() {
        settings.model = when (binding.modelGroup.checkedRadioButtonId) {
            R.id.modelSonnet -> ClaudeLlmClient.MODEL_SONNET
            R.id.modelHaiku -> ClaudeLlmClient.MODEL_HAIKU
            else -> ClaudeLlmClient.MODEL_OPUS
        }
        settings.micPath = when (binding.micGroup.checkedRadioButtonId) {
            R.id.micDirect -> MicPath.DIRECT
            R.id.micActivity -> MicPath.ACTIVITY
            else -> MicPath.AUTO
        }
        settings.showBubble = binding.switchBubble.isChecked
        settings.speak = binding.switchSpeak.isChecked
        settings.followUp = binding.switchFollowUp.isChecked
        settings.bargeIn = binding.switchBargeIn.isChecked
        settings.includeHidden = binding.switchHidden.isChecked
        binding.maxSteps.text.toString().toIntOrNull()?.let { settings.maxSteps = it }
        settings.extraBlocked = binding.extraBlocked.text.toString().lines()
        settings.allowed = binding.allowed.text.toString().lines()
        VoiceAccessibilityService.instance?.applySettings()
    }
}
