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
import com.mslee.galaxyvoice.data.ExitLog
import com.mslee.galaxyvoice.data.LogText
import com.mslee.galaxyvoice.data.SecureStore
import com.mslee.galaxyvoice.databinding.ActivityMainBinding
import com.mslee.galaxyvoice.databinding.ItemLogBinding
import com.mslee.galaxyvoice.service.VoiceAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 첫 화면: 상태, 글자로 명령하기, 최근 명령 기록. */
class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var settings: AppSettings
    private lateinit var secure: SecureStore
    private lateinit var log: CommandLog
    private var logUpdates: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        Ui.applyInsets(binding.root)
        settings = AppSettings(this)
        secure = SecureStore(this)
        log = CommandLog(this)

        binding.setupButton.setOnClickListener { openSetup() }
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
                }
                .setNegativeButton("취소", null)
                .show()
        }
    }

    override fun onStart() {
        super.onStart()
        logUpdates = CoroutineScope(Dispatchers.Main.immediate).launch {
            CommandLog.changes.collect { refreshLog() }
        }
    }

    override fun onStop() {
        logUpdates?.cancel()
        super.onStop()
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
        if (ExitLog.collect(this, settings)) VoiceAccessibilityService.instance?.applySettings()
        val exits = if (missing == null) ExitLog.unacknowledged(this) else emptyList()
        when {
            missing != null -> {
                binding.noticeText.text = missing
                binding.noticeButton.text = "설치 점검 열기"
                binding.noticeButton.setOnClickListener { openSetup() }
            }
            exits.isNotEmpty() -> {
                val last = exits.last()
                binding.noticeText.text = "갤럭시가 ${LogText.time(last.atMillis)}에 꺼졌습니다(${last.label})" +
                    (if (exits.size > 1) " 외 ${exits.size - 1}번" else "") +
                    ". 지금은 다시 켜져 있습니다. 기록을 공유해 주시면 원인을 고치겠습니다."
                binding.noticeButton.text = "종료 기록 보기"
                binding.noticeButton.setOnClickListener { showExits() }
            }
        }
        binding.notice.visibility = if (missing == null && exits.isEmpty()) View.GONE else View.VISIBLE
    }

    private suspend fun refreshLog() {
        val entries = withContext(Dispatchers.IO) { log.all() }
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

    /** 앱이 왜 꺼졌는지(시스템이 기억하는 종료 이유와 오류 내용). 공유하거나 확인하면 알림이 사라진다. */
    private fun showExits() {
        val text = ExitLog.shareText(this)
        MaterialAlertDialogBuilder(this)
            .setTitle("종료 기록")
            .setMessage(text.take(3000))
            .setPositiveButton("확인") { _, _ ->
                ExitLog.acknowledge(this)
                refresh()
            }
            .setNeutralButton("공유") { _, _ ->
                ExitLog.acknowledge(this)
                Ui.shareText(this, "galaxy-exits.txt", Ui.deviceLine() + "\n\n" + text)
                refresh()
            }
            .show()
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
