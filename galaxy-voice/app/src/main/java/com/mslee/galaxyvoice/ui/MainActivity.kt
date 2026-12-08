package com.mslee.galaxyvoice.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mslee.galaxyvoice.data.AppSettings
import com.mslee.galaxyvoice.data.CommandLog
import com.mslee.galaxyvoice.data.LogEntry
import com.mslee.galaxyvoice.data.LogText
import com.mslee.galaxyvoice.data.SecureStore
import com.mslee.galaxyvoice.databinding.ActivityMainBinding
import com.mslee.galaxyvoice.databinding.ItemLogBinding
import com.mslee.galaxyvoice.service.VoiceAccessibilityService

/** 첫 화면: 상태, 글자로 명령하기, 최근 명령 기록. */
class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var settings: AppSettings
    private lateinit var secure: SecureStore
    private lateinit var log: CommandLog

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        Ui.applyInsets(binding.root)
        settings = AppSettings(this)
        secure = SecureStore(this)
        log = CommandLog(this)

        binding.setupButton.setOnClickListener { openSetup() }
        binding.noticeButton.setOnClickListener { openSetup() }
        binding.settingsButton.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        binding.runButton.setOnClickListener { runTyped() }
        binding.micButton.setOnClickListener {
            val service = VoiceAccessibilityService.instance
            if (service == null) needService() else service.controller.startVoice()
        }
        binding.commandInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                runTyped()
                true
            } else {
                false
            }
        }
        binding.clearButton.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setMessage("명령 기록을 모두 지울까요?")
                .setPositiveButton("지우기") { _, _ ->
                    log.clear()
                    refresh()
                }
                .setNegativeButton("취소", null)
                .show()
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun openSetup() = startActivity(Intent(this, SetupActivity::class.java))

    private fun needService() {
        Ui.toast(this, "접근성에서 ‘갤럭시’를 먼저 켜 주세요.")
        openSetup()
    }

    private fun runTyped() {
        val text = binding.commandInput.text.toString().trim()
        if (text.isEmpty()) return
        val service = VoiceAccessibilityService.instance ?: return needService()
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(binding.commandInput.windowToken, 0)
        binding.commandInput.setText("")
        service.controller.runTyped(text)
    }

    private fun refresh() {
        val serviceOn = VoiceAccessibilityService.instance != null
        val hasKey = secure.hasApiKey
        binding.statusLine.text = buildString {
            append(if (serviceOn) "접근성 서비스 켜짐" else "접근성 서비스 꺼짐")
            append(" · ")
            append(if (hasKey) "API 키 저장됨" else "API 키 없음")
            append('\n')
            append("모델 ").append(settings.model)
        }
        val missing = when {
            !serviceOn && !hasKey -> "아직 준비가 끝나지 않았습니다. 설치 점검에서 접근성 서비스를 켜고 Claude API 키를 입력해 주세요."
            !serviceOn -> "접근성 서비스가 꺼져 있어 화면을 조작할 수 없습니다. 설치 점검에서 켜 주세요."
            !hasKey -> "Claude API 키가 없습니다. 앱 열기·볼륨 같은 빠른 명령만 동작합니다."
            else -> null
        }
        binding.notice.visibility = if (missing == null) View.GONE else View.VISIBLE
        binding.noticeText.text = missing.orEmpty()

        val entries = log.all()
        binding.emptyLog.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
        binding.clearButton.visibility = if (entries.isEmpty()) View.GONE else View.VISIBLE
        binding.logList.removeAllViews()
        for (entry in entries) {
            val row = ItemLogBinding.inflate(layoutInflater, binding.logList, false)
            row.line1.text = entry.record.command.ifBlank { "(빈 명령)" }
            row.line2.text = LogText.time(entry.record.startedAtMillis) + " · " + LogText.summary(entry)
            row.root.setOnClickListener { showEntry(entry) }
            binding.logList.addView(row.root)
        }
    }

    private fun showEntry(entry: LogEntry) {
        MaterialAlertDialogBuilder(this)
            .setTitle(entry.record.command.take(60))
            .setMessage(LogText.detail(entry, withScreens = false))
            .setPositiveButton("닫기", null)
            .setNeutralButton("공유") { _, _ -> chooseShare(entry) }
            .show()
    }

    /** 문제를 알릴 때는 화면 내용이 있어야 원인을 찾을 수 있지만, 화면 글자가 드러나므로 고르게 한다. */
    private fun chooseShare(entry: LogEntry) {
        val options = arrayOf("화면 내용 포함 (문제 해결에 필요)", "명령과 단계만")
        MaterialAlertDialogBuilder(this)
            .setTitle("무엇을 보낼까요?")
            .setItems(options) { _, which ->
                val text = LogText.detail(entry, withScreens = which == 0, header = Ui.deviceLine())
                Ui.shareText(this, "galaxy-log.txt", text)
            }
            .setNegativeButton("취소", null)
            .show()
    }
}
