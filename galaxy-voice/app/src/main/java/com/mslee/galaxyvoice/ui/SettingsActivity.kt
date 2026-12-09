package com.mslee.galaxyvoice.ui

import android.content.Intent
import android.os.Bundle
import android.widget.SeekBar
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mslee.galaxyvoice.BuildConfig
import com.mslee.galaxyvoice.R
import com.mslee.galaxyvoice.agent.ClaudeLlmClient
import com.mslee.galaxyvoice.core.voice.WakeSensitivity
import com.mslee.galaxyvoice.data.AppSettings
import com.mslee.galaxyvoice.data.EndWait
import com.mslee.galaxyvoice.data.MicPath
import com.mslee.galaxyvoice.data.RecognizerChoice
import com.mslee.galaxyvoice.data.SecureStore
import com.mslee.galaxyvoice.databinding.ActivitySettingsBinding
import com.mslee.galaxyvoice.service.VoiceAccessibilityService
import com.mslee.galaxyvoice.voice.SpeechOutput
import com.mslee.galaxyvoice.voice.Tuning
import com.mslee.galaxyvoice.voice.WakeModel
import kotlinx.coroutines.CoroutineExceptionHandler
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
    // 이 화면의 오류가 같은 프로세스의 접근성 서비스까지 끄지 않게 받아 둔다.
    private val scope = CoroutineScope(
        Dispatchers.Main.immediate + Job() +
            CoroutineExceptionHandler { _, e -> android.util.Log.e("Galaxy", "화면 작업 오류", e) },
    )
    private var voiceLabel: String? = null

    /** '들어 보기'용. 저장하지 않은 속도·높낮이·목소리로 읽는다. */
    private val previewEngine = lazy { SpeechOutput(this) { Tuning(rateValue(), pitchValue(), voice) } }

    private val preview by previewEngine

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        Ui.applyInsets(binding.root)
        settings = AppSettings(this)
        secure = SecureStore(this)

        if (savedInstanceState == null) {
            load()
        } else {
            voice = if (savedInstanceState.containsKey("ttsVoice")) savedInstanceState.getString("ttsVoice") else settings.ttsVoice
            voiceLabel = savedInstanceState.getString("ttsVoiceLabel")
        }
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
        scope.launch { WakeModel.state.collect(::showWake) }
        WakeModel.check(this)
        binding.wakeDownload.setOnClickListener {
            when (WakeModel.state.value) {
                is WakeModel.State.Downloading -> WakeModel.cancel()
                WakeModel.State.Ready -> askDeleteModel()
                else -> askDownloadModel()
            }
        }
        binding.switchWake.setOnCheckedChangeListener { view, on ->
            val state = WakeModel.state.value
            // 손으로 켰을 때만 묻는다(화면을 되살리며 값이 채워질 때는 묻지 않는다).
            if (on && view.isPressed && (state == WakeModel.State.Missing || state is WakeModel.State.Failed)) askDownloadModel()
        }
        binding.wakeTest.setOnClickListener {
            // 시험은 지금 고른 민감도로 한다.
            settings.wakeSensitivity = wakeChoice()
            VoiceAccessibilityService.instance?.wake?.refresh()
            startActivity(Intent(this, WakeTestActivity::class.java))
        }
        binding.save.setOnClickListener {
            save()
            Ui.toast(this, "저장했습니다.")
            finish()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("ttsVoice", voice)
        outState.putString("ttsVoiceLabel", voiceLabel)
    }

    override fun onDestroy() {
        scope.cancel()
        if (previewEngine.isInitialized()) preview.shutdown()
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

    private fun wakeChoice() = when (binding.wakeGroup.checkedRadioButtonId) {
        R.id.wakeStrict -> WakeSensitivity.STRICT
        R.id.wakeLoose -> WakeSensitivity.LOOSE
        else -> WakeSensitivity.NORMAL
    }

    private fun showWake(state: WakeModel.State) {
        binding.wakeStatus.text = when (state) {
            WakeModel.State.Deleting -> "인식 모델을 지우고 있습니다."
            WakeModel.State.Missing -> "인식 모델: 아직 없습니다(약 72MB, 한 번만 내려받습니다)."
            is WakeModel.State.Downloading -> "인식 모델: 내려받는 중 ${state.percent}% — 화면을 닫아도 계속 받습니다."
            is WakeModel.State.Failed -> "인식 모델: 내려받지 못했습니다. ${state.message}"
            WakeModel.State.Ready -> "인식 모델: 준비됨. " +
                (VoiceAccessibilityService.instance?.wake?.status?.let { "지금 상태: $it" } ?: "접근성에서 ‘갤럭시’를 켜면 듣기 시작합니다.")
        }
        binding.wakeDownload.isEnabled = state != WakeModel.State.Deleting
        binding.wakeDownload.text = when (state) {
            is WakeModel.State.Downloading -> "내려받기 멈춤"
            WakeModel.State.Deleting -> "모델 지우는 중"
            WakeModel.State.Ready -> "모델 지우기"
            is WakeModel.State.Failed -> "다시 내려받기"
            WakeModel.State.Missing -> "인식 모델 내려받기"
        }
        binding.wakeTest.isEnabled = state == WakeModel.State.Ready
    }

    private fun askDownloadModel() {
        MaterialAlertDialogBuilder(this)
            .setTitle("인식 모델 내려받기")
            .setMessage(
                "‘갤럭시’를 폰 안에서 알아듣는 한국어 인식 모델(약 72MB)을 내려받습니다. 와이파이에서 받기를 권합니다. " +
                    "받는 동안 다른 화면으로 가도 됩니다.",
            )
            .setPositiveButton("내려받기") { _, _ -> WakeModel.download(this) }
            .setNegativeButton("나중에", null)
            .show()
    }

    private fun askDeleteModel() {
        MaterialAlertDialogBuilder(this)
            .setMessage("인식 모델을 폰에서 지울까요? 호출어 듣기가 꺼지고, 다시 쓰려면 새로 내려받아야 합니다.")
            .setPositiveButton("지우기") { _, _ ->
                binding.switchWake.isChecked = false
                settings.wakeWord = false
                WakeModel.delete(this)
            }
            .setNegativeButton("취소", null)
            .show()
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
        binding.switchWake.isChecked = settings.wakeWord
        binding.wakeGroup.check(
            when (settings.wakeSensitivity) {
                WakeSensitivity.STRICT -> R.id.wakeStrict
                WakeSensitivity.LOOSE -> R.id.wakeLoose
                WakeSensitivity.NORMAL -> R.id.wakeNormal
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
        binding.switchUntilClosed.isChecked = settings.untilClosed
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
        settings.wakeWord = binding.switchWake.isChecked
        settings.wakeSensitivity = wakeChoice()
        settings.listenTone = binding.switchTone.isChecked
        settings.dictionary = binding.dictionary.text.toString().lines()
        settings.ttsRate = rateValue()
        settings.ttsPitch = pitchValue()
        settings.ttsVoice = voice
        settings.showBubble = binding.switchBubble.isChecked
        settings.speak = binding.switchSpeak.isChecked
        settings.followUp = binding.switchFollowUp.isChecked
        settings.untilClosed = binding.switchUntilClosed.isChecked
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
