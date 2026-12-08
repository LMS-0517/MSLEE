package com.mslee.galaxyvoice.ui

import android.os.Bundle
import android.widget.SeekBar
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mslee.galaxyvoice.BuildConfig
import com.mslee.galaxyvoice.R
import com.mslee.galaxyvoice.agent.ClaudeLlmClient
import com.mslee.galaxyvoice.data.AppSettings
import com.mslee.galaxyvoice.data.EndWait
import com.mslee.galaxyvoice.data.MicPath
import com.mslee.galaxyvoice.data.RecognizerChoice
import com.mslee.galaxyvoice.data.SecureStore
import com.mslee.galaxyvoice.databinding.ActivitySettingsBinding
import com.mslee.galaxyvoice.service.VoiceAccessibilityService
import com.mslee.galaxyvoice.voice.SpeechOutput
import com.mslee.galaxyvoice.voice.Tuning
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** 설정: API 키, 모델, 마이크 방식, 동작 옵션, 조작하지 않을 앱. '저장'을 눌러야 반영된다(API 키는 바로 저장). */
class SettingsActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySettingsBinding
    private lateinit var settings: AppSettings
    private lateinit var secure: SecureStore

    /** 고른 목소리(저장 전). */
    private var voice: String? = null
    private val scope = CoroutineScope(Dispatchers.Main.immediate + Job())
    private var voiceLabel: String? = null

    /** '들어 보기'용. 저장하지 않은 속도·높낮이·목소리로 읽는다. */
    private val preview by lazy { SpeechOutput(this) { Tuning(rateValue(), pitchValue(), voice) } }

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
        val showTts = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) = showTtsLabels()
            override fun onStartTrackingTouch(bar: SeekBar?) = Unit
            override fun onStopTrackingTouch(bar: SeekBar?) = Unit
        }
        binding.rate.setOnSeekBarChangeListener(showTts)
        binding.pitch.setOnSeekBarChangeListener(showTts)
        showTtsLabels()
        showVoice()
        binding.voicePick.setOnClickListener { pickVoice() }
        binding.voiceTry.setOnClickListener {
            preview.stop()
            scope.launch { preview.speak("안녕하세요. 갤럭시입니다. 무엇을 도와드릴까요?") }
        }
        binding.save.setOnClickListener {
            save()
            Ui.toast(this, "저장했습니다.")
            finish()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        preview.shutdown()
        super.onDestroy()
    }

    private fun rateValue() = AppSettings.TTS_MIN + binding.rate.progress * 0.1f
    private fun pitchValue() = AppSettings.TTS_MIN + binding.pitch.progress * 0.1f
    private fun progressOf(value: Float) = Math.round((value - AppSettings.TTS_MIN) / 0.1f)

    private fun showTtsLabels() {
        binding.rateLabel.text = "읽는 속도: %.1f배".format(rateValue())
        binding.pitchLabel.text = "목소리 높낮이: %.1f (낮을수록 굵은 목소리)".format(pitchValue())
    }

    private fun showVoice() {
        binding.voiceName.text = "목소리: " + when {
            voice == null -> "엔진 기본 한국어 목소리"
            voiceLabel != null -> voiceLabel
            else -> voice
        }
    }

    private fun pickVoice() {
        scope.launch {
            val voices = preview.voices()
            if (voices.isEmpty()) {
                Ui.toast(this@SettingsActivity, "고를 수 있는 한국어 목소리가 없습니다. 폰의 텍스트 음성 변환 설정을 확인해 주세요.")
                return@launch
            }
            val labels = (listOf("엔진 기본 한국어 목소리") + voices.map { it.label }).toTypedArray()
            val checked = voices.indexOfFirst { it.name == voice } + 1
            MaterialAlertDialogBuilder(this@SettingsActivity)
                .setTitle("목소리 고르기")
                .setSingleChoiceItems(labels, checked) { dialog, which ->
                    val chosen = voices.getOrNull(which - 1)
                    voice = chosen?.name
                    voiceLabel = chosen?.label
                    showVoice()
                    preview.stop()
                    scope.launch { preview.speak("이 목소리로 읽어 드립니다.") }
                    dialog.dismiss()
                }
                .setNegativeButton("닫기", null)
                .show()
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
        binding.recGroup.check(
            when (settings.recognizerChoice) {
                RecognizerChoice.GOOGLE -> R.id.recGoogle
                RecognizerChoice.DEVICE -> R.id.recDevice
                RecognizerChoice.AUTO -> R.id.recAuto
            },
        )
        binding.waitGroup.check(
            when (settings.endWait) {
                EndWait.SHORT -> R.id.waitShort
                EndWait.LONG -> R.id.waitLong
                EndWait.NORMAL -> R.id.waitNormal
            },
        )
        binding.switchTone.isChecked = settings.listenTone
        binding.dictionary.setText(settings.dictionary.joinToString("\n"))
        binding.rate.progress = progressOf(settings.ttsRate)
        binding.pitch.progress = progressOf(settings.ttsPitch)
        voice = settings.ttsVoice
        binding.switchBubble.isChecked = settings.showBubble
        binding.switchSpeak.isChecked = settings.speak
        binding.switchFollowUp.isChecked = settings.followUp
        binding.switchBargeIn.isChecked = settings.bargeIn
        binding.switchFollowMusic.isChecked = settings.followUpOverMusic
        binding.switchHidden.isChecked = settings.includeHidden
        binding.switchPhotos.isChecked = settings.screenPhotos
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
        val choice = when (binding.recGroup.checkedRadioButtonId) {
            R.id.recGoogle -> RecognizerChoice.GOOGLE
            R.id.recDevice -> RecognizerChoice.DEVICE
            else -> RecognizerChoice.AUTO
        }
        if (choice != settings.recognizerChoice) settings.recognizerChoice = choice
        settings.endWait = when (binding.waitGroup.checkedRadioButtonId) {
            R.id.waitShort -> EndWait.SHORT
            R.id.waitLong -> EndWait.LONG
            else -> EndWait.NORMAL
        }
        settings.listenTone = binding.switchTone.isChecked
        settings.dictionary = binding.dictionary.text.toString().lines()
        settings.ttsRate = rateValue()
        settings.ttsPitch = pitchValue()
        settings.ttsVoice = voice
        settings.showBubble = binding.switchBubble.isChecked
        settings.speak = binding.switchSpeak.isChecked
        settings.followUp = binding.switchFollowUp.isChecked
        settings.bargeIn = binding.switchBargeIn.isChecked
        settings.followUpOverMusic = binding.switchFollowMusic.isChecked
        settings.includeHidden = binding.switchHidden.isChecked
        settings.screenPhotos = binding.switchPhotos.isChecked
        binding.maxSteps.text.toString().toIntOrNull()?.let { settings.maxSteps = it }
        settings.extraBlocked = binding.extraBlocked.text.toString().lines()
        settings.allowed = binding.allowed.text.toString().lines()
        VoiceAccessibilityService.instance?.applySettings()
    }
}
