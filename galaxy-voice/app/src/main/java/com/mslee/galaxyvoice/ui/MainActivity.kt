package com.mslee.galaxyvoice.ui

import android.content.Intent
import androidx.core.net.toUri
import android.provider.Settings
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mslee.galaxyvoice.R
import com.mslee.galaxyvoice.agent.ClaudeLlmClient
import com.mslee.galaxyvoice.core.agent.ConnState
import com.mslee.galaxyvoice.core.agent.Connection
import com.mslee.galaxyvoice.core.agent.LlmException
import com.mslee.galaxyvoice.data.AppSettings
import com.mslee.galaxyvoice.data.ConnectionStatus
import com.mslee.galaxyvoice.service.Net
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 첫 화면: 상태, 글자로 명령하기, 최근 명령 기록. */
class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var settings: AppSettings
    private lateinit var secure: SecureStore
    private lateinit var log: CommandLog
    private lateinit var connection: ConnectionStatus
    private var logUpdates: Job? = null
    private val scope = MainScope()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        Ui.applyInsets(binding.root)
        settings = AppSettings(this)
        secure = SecureStore(this)
        log = CommandLog(this)
        connection = ConnectionStatus(this)

        binding.setupButton.setOnClickListener { openSetup() }
        binding.settingsButton.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        binding.shortcutsButton.setOnClickListener { startActivity(Intent(this, ShortcutsActivity::class.java)) }
        binding.connCheck.setOnClickListener { checkKey() }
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
            launch { CommandLog.changes.collect { refreshLog() } }
            ConnectionStatus.updates.collect { refreshConnection() }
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

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Claude 연결 상태. 실제 명령의 성공·실패 기록과 폰의 인터넷 상태로만 정한다
     * (이 화면을 열 때 요금이 드는 요청을 보내지 않는다).
     */
    private fun refreshConnection() {
        val facts = connection.facts(secure.hasApiKey, Net.online(this))
        val state = Connection.derive(facts)
        binding.connTitle.text = "AI 연결: ${state.title}"
        binding.connTitle.setTextColor(getColor(when (state) { ConnState.OK -> R.color.ok; ConnState.UNKNOWN -> R.color.working; else -> R.color.warn }))
        binding.connDetail.text = buildString {
            append(Connection.keyCheckNote(facts) ?: state.advice)
            append("\n마지막 성공: ").append(if (facts.lastOkAt > 0) LogText.time(facts.lastOkAt) else "없음")
            facts.lastFailKind?.let { kind ->
                if (facts.lastFailAt > 0) append("\n마지막 실패: ").append(LogText.time(facts.lastFailAt)).append(" · ").append(Connection.failLabel(kind))
            }
        }
        val (label, action) = when (state) {
            ConnState.NO_KEY -> "키 입력" to { Ui.askApiKey(this, secure) { refresh() } }
            ConnState.BAD_KEY -> "키 다시 입력" to { Ui.askApiKey(this, secure) { refresh() } }
            ConnState.NO_CREDIT -> "결제 화면 열기" to { openLink(BILLING_URL) }
            ConnState.OFFLINE -> "인터넷 설정" to { openInternetSettings() }
            else -> null to {}
        }
        binding.connAction.visibility = if (label == null) View.GONE else View.VISIBLE
        binding.connAction.text = label.orEmpty()
        binding.connAction.setOnClickListener { action() }
        binding.connCheck.visibility = if (secure.hasApiKey && state != ConnState.OFFLINE) View.VISIBLE else View.GONE
    }

    /** 요금 없는 키 확인(모델 목록만 받아 본다). 크레딧은 알 수 없다. */
    private fun checkKey() {
        val key = secure.apiKey() ?: return refreshConnection()
        binding.connCheck.isEnabled = false
        binding.connTitle.text = "AI 연결: 확인 중…"
        val startedAt = System.currentTimeMillis()
        scope.launch {
            val client = ClaudeLlmClient(key, settings.model)
            try {
                client.checkKey()
                if (startedAt >= connection.keySavedAt) connection.recordKeyChecked()
                Ui.toast(this@MainActivity, "키가 맞습니다. 크레딧은 다음 명령에서 확인됩니다.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: LlmException) {
                if (startedAt >= connection.keySavedAt) connection.recordFail(e)
                Ui.toast(this@MainActivity, e.spoken())
            } catch (e: Exception) {
                Ui.toast(this@MainActivity, "확인하지 못했습니다: ${e.javaClass.simpleName}")
            } finally {
                client.close()
            }
            binding.connCheck.isEnabled = true
            refreshConnection()
        }
    }

    private fun openLink(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
        } catch (e: Exception) {
            Ui.toast(this, "브라우저를 열 수 없습니다.")
        }
    }

    private fun openInternetSettings() {
        for (intent in listOf(Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY), Intent(Settings.ACTION_WIRELESS_SETTINGS))) {
            try {
                startActivity(intent)
                return
            } catch (e: Exception) {
                // 다음 것을 연다
            }
        }
    }

    private fun refresh() {
        refreshConnection()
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
            !hasKey -> null // 연결 상태 칸에서 알린다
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

    private companion object {
        const val BILLING_URL = "https://platform.claude.com/settings/billing"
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
