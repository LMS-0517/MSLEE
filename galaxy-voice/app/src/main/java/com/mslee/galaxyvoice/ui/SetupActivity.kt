package com.mslee.galaxyvoice.ui

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import com.mslee.galaxyvoice.R
import com.mslee.galaxyvoice.agent.ClaudeLlmClient
import com.mslee.galaxyvoice.core.agent.LlmException
import com.mslee.galaxyvoice.core.agent.Redact
import com.mslee.galaxyvoice.data.AppSettings
import com.mslee.galaxyvoice.data.ConnectionStatus
import com.mslee.galaxyvoice.data.SecureStore
import com.mslee.galaxyvoice.databinding.ActivitySetupBinding
import com.mslee.galaxyvoice.databinding.ItemCheckBinding
import com.mslee.galaxyvoice.service.VoiceAccessibilityService
import com.mslee.galaxyvoice.voice.SpeechInput
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 설치 점검: 권한을 하나씩 켜고, 폰에서만 확인할 수 있는 세 가지(마이크·화면 읽기·Claude 연결)를 시험한다.
 * 시험 결과는 그대로 공유할 수 있어, 안 되는 부분을 고치는 데 쓴다.
 */
class SetupActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySetupBinding
    private lateinit var settings: AppSettings
    private lateinit var secure: SecureStore
    // 이 화면의 오류가 같은 프로세스의 접근성 서비스까지 끄지 않게 받아 둔다.
    private val scope = CoroutineScope(
        Dispatchers.Main.immediate + Job() +
            CoroutineExceptionHandler { _, e -> android.util.Log.e("Galaxy", "화면 작업 오류", e) },
    )
    private var results = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySetupBinding.inflate(layoutInflater)
        setContentView(binding.root)
        Ui.applyInsets(binding.root)
        settings = AppSettings(this)
        secure = SecureStore(this)
        results = savedInstanceState?.getString(KEY_RESULTS).orEmpty()

        binding.rowAccessibility.action.setOnClickListener { open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        binding.appInfoButton.setOnClickListener { openAppInfo() }
        binding.rowMic.action.setOnClickListener { requestMic() }
        binding.rowKey.action.setOnClickListener { Ui.askApiKey(this, secure) { refresh() } }
        binding.rowBattery.action.setOnClickListener {
            open(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:$packageName".toUri()))
        }
        binding.rowPhone.action.setOnClickListener { requestPhone() }
        binding.rowAssistant.action.setOnClickListener {
            open(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS), Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
        }
        binding.testMic.setOnClickListener { testMic() }
        binding.testScreen.setOnClickListener { testScreen() }
        binding.testClaude.setOnClickListener { testClaude() }
        binding.shareResult.setOnClickListener {
            Ui.shareText(this, "galaxy-test.txt", Ui.deviceLine() + "\n\n" + results)
        }
    }

    override fun onResume() {
        super.onResume()
        pendingReport?.let {
            pendingReport = null
            addResult(it)
        }
        refresh()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_RESULTS, results)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // ── 점검표 ─────────────────────────────────────────────────

    private fun refresh() {
        val connected = VoiceAccessibilityService.instance != null
        val enabled = VoiceAccessibilityService.isEnabledInSettings(this)
        row(
            binding.rowAccessibility, connected, "1. 접근성 서비스",
            when {
                connected -> "켜져 있습니다."
                enabled -> "켜져 있지만 응답이 없습니다. 접근성 화면에서 껐다가 다시 켜 주세요."
                else -> "설정 > 접근성 > 설치된 앱 > 갤럭시를 켜 주세요. 화면을 읽고 대신 누르는 데 필요합니다."
            },
            "열기",
        )
        binding.restrictedBox.visibility = if (connected) View.GONE else View.VISIBLE

        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        row(binding.rowMic, mic, "2. 마이크 권한", if (mic) "허용됨." else "음성 명령을 들으려면 필요합니다.", "허용")

        val key = secure.hasApiKey
        row(
            binding.rowKey, key, "3. Claude API 키",
            if (key) "저장됨 (${secure.apiKeyHint() ?: "다시 입력 필요"})." else "여러 화면을 거치는 명령에 필요합니다. 빠른 명령은 키 없이도 됩니다.",
            if (key) "변경" else "입력",
        )

        val battery = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        row(
            binding.rowBattery, battery, "4. 배터리 제한 없음 (권장)",
            if (battery) "제한 없음으로 설정됨." else "절전 기능이 서비스를 끄지 않게 합니다.",
            "설정",
        )

        val assistant = try {
            getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_ASSISTANT)
        } catch (e: Exception) {
            false
        }
        row(
            binding.rowAssistant, assistant, "5. 홈 버튼 길게 눌러 부르기 (선택)",
            if (assistant) "기본 디지털 어시스턴트 앱으로 설정됨." else "‘디지털 어시스턴트 앱’을 갤럭시로 바꾸면 홈 버튼을 길게 눌러 부를 수 있습니다.",
            "열기",
        )

        val contacts = checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        val calls = checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        row(
            binding.rowPhone, contacts && calls, "6. 연락처·전화 (선택)",
            when {
                contacts && calls -> "허용됨. ‘엄마한테 전화해’처럼 이름으로 전화·문자할 수 있습니다(확인 후)."
                contacts -> "연락처만 허용됨. 전화는 번호를 채운 전화 화면까지만 열고, 통화 버튼은 직접 누릅니다."
                else -> "이름으로 전화·문자하려면 연락처 권한이 필요합니다. 연락처는 폰 안에서만 찾고 Claude에게 보내지 않습니다. 허용하지 않아도 다른 기능은 그대로 됩니다."
            },
            if (contacts && calls) "확인" else "허용",
        )

        binding.result.text = results.ifBlank { "시험 결과가 여기에 표시됩니다." }
        binding.shareResult.visibility = if (results.isBlank()) View.GONE else View.VISIBLE
    }

    private fun row(row: ItemCheckBinding, done: Boolean, title: String, desc: String, action: String) {
        row.mark.text = if (done) "✓" else "·"
        row.mark.setTextColor(getColor(if (done) R.color.ok else R.color.warn))
        row.title.text = title
        row.desc.text = desc
        row.action.text = action
    }

    private fun open(vararg intents: Intent) {
        for (intent in intents) {
            try {
                startActivity(intent)
                return
            } catch (e: Exception) {
                // 이 폰에 없는 설정 화면이면 다음 것을 연다
            }
        }
        openAppInfo()
    }

    private fun openAppInfo() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))
        } catch (e: Exception) {
            Ui.toast(this, "설정 > 애플리케이션 > 갤럭시를 직접 열어 주세요.")
        }
    }

    private fun requestMic() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
    }

    private fun requestPhone() {
        val missing = arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            openAppInfo()
            return
        }
        requestPermissions(missing.toTypedArray(), REQUEST_PHONE)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_PHONE) {
            val refusedForGood = permissions.indices.any { i ->
                grantResults.getOrNull(i) != PackageManager.PERMISSION_GRANTED && !shouldShowRequestPermissionRationale(permissions[i])
            }
            if (refusedForGood) Ui.toast(this, "다시 허용하려면 앱 정보 > 권한에서 연락처·전화를 켜 주세요.")
            refresh()
            return
        }
        if (requestCode != REQUEST_MIC) return
        val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        if (!granted && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            // 두 번 거절하면 창이 더 뜨지 않으므로 앱 정보 화면에서 직접 켜야 한다.
            Ui.toast(this, "앱 정보 > 권한 > 마이크에서 허용해 주세요.")
            openAppInfo()
        }
        refresh()
    }

    // ── 시험 ───────────────────────────────────────────────────

    private fun addResult(text: String) {
        results = (text.trim() + "\n\n" + results).trim()
        binding.result.text = results
        binding.shareResult.visibility = View.VISIBLE
    }

    private fun testMic() {
        val service = VoiceAccessibilityService.instance
        if (service != null) {
            service.controller.testMic()
            return
        }
        // 접근성 서비스가 꺼져 있으면 이 화면에서 음성 인식만 확인한다.
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Ui.toast(this, "마이크 권한부터 허용해 주세요.")
            return
        }
        binding.testMic.isEnabled = false
        binding.result.text = "듣는 중… ‘안녕하세요’라고 말해 보세요."
        scope.launch {
            val input = SpeechInput(this@SetupActivity, settings)
            val heard = input.listen { binding.result.text = "듣는 중… $it" }
            addResult(
                "[마이크 시험 — 이 화면에서만]\n" +
                    "음성 인식 서비스: ${input.describeServices()}\n" +
                    "결과: ${SpeechInput.describe(heard)}\n" +
                    "접근성 서비스를 켠 뒤 한 번 더 시험해 주세요(다른 앱 위에서도 들리는지 확인).",
            )
            binding.testMic.isEnabled = true
        }
    }

    private fun testScreen() {
        val service = VoiceAccessibilityService.instance
        if (service == null) {
            Ui.toast(this, "접근성에서 ‘갤럭시’를 먼저 켜 주세요.")
            return
        }
        service.controller.testScreen()
    }

    private fun testClaude() {
        val key = secure.apiKey()
        if (key == null) {
            Ui.toast(this, "Claude API 키부터 입력해 주세요.")
            return
        }
        val model = settings.model
        binding.testClaude.isEnabled = false
        binding.result.text = "Claude에 연결하는 중…"
        scope.launch {
            val started = System.currentTimeMillis()
            val report = try {
                val client = ClaudeLlmClient(key, model)
                val answer = try { client.ping() } finally { client.close() }
                ConnectionStatus(this@SetupActivity).let { if (started >= it.keySavedAt) it.recordOk() }
                "성공 — 응답 \"${answer.take(40)}\" (${System.currentTimeMillis() - started}ms)"
            } catch (e: LlmException) {
                ConnectionStatus(this@SetupActivity).let { if (started >= it.keySavedAt) it.recordFail(e) }
                "실패 — ${e.spoken()}\n분류: ${e.kind}\n내용: ${Redact.secrets(e.message.orEmpty()).take(600)}"
            } catch (e: Exception) {
                "실패 — ${e.javaClass.name}: ${e.message.orEmpty().take(600)}"
            }
            addResult("[Claude 연결 시험]\n모델: $model\n$report")
            binding.testClaude.isEnabled = true
        }
    }

    companion object {
        private const val REQUEST_MIC = 1
        private const val REQUEST_PHONE = 2
        private const val KEY_RESULTS = "results"

        /** 서비스가 시험을 마치고 이 화면으로 돌아오며 남기는 결과. */
        @Volatile
        var pendingReport: String? = null
    }
}
