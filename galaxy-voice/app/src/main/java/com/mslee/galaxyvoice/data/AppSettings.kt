package com.mslee.galaxyvoice.data

import android.content.Context
import androidx.core.content.edit
import com.mslee.galaxyvoice.agent.ClaudeLlmClient
import com.mslee.galaxyvoice.core.agent.AgentConfig
import com.mslee.galaxyvoice.core.agent.Shortcut
import com.mslee.galaxyvoice.core.agent.Shortcuts
import com.mslee.galaxyvoice.core.safety.BlockedApps
import com.mslee.galaxyvoice.core.voice.WakeSensitivity

/** 마이크를 여는 방식. */
enum class MicPath(val label: String) {
    AUTO("자동"),
    /** 접근성 서비스에서 바로 듣는다(화면이 바뀌지 않는다). */
    DIRECT("바로 듣기"),
    /** 투명한 듣기 화면을 잠깐 띄워 듣는다(백그라운드 마이크가 막힌 폰용). */
    ACTIVITY("듣기 화면"),
}

/** 먼저 쓸 음성 인식 엔진. */
enum class RecognizerChoice(val label: String) {
    /** 구글을 먼저 써 보고, 이 폰에서 된 쪽을 기억한다. */
    AUTO("자동"),
    GOOGLE("구글"),
    /** 폰 설정의 기본 음성 인식(삼성 등). */
    DEVICE("폰 기본"),
}

/** 말이 끝났다고 보기 전에 기다리는 정도. 말을 천천히 하거나 중간에 쉬면 길게. */
enum class EndWait(val label: String, val silenceMs: Long, val unfinishedMs: Long, val unsureMs: Long, val finishedMs: Long) {
    SHORT("짧게", 1200, 1800, 0, 0),
    NORMAL("보통", 1800, 2500, 1000, 0),
    LONG("길게", 2500, 3500, 1800, 1200),
}

/** 폰 안에 저장하는 설정. API 키는 여기 두지 않고 [SecureStore]에 둔다. */
class AppSettings(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var model: String
        get() {
            // v0.3.0: 기본 모델을 Haiku로 바꿨다. 예전 버전에서 설정을 저장하면 그때 기본값(Opus)이 함께 저장됐으므로
            // 한 번만 Haiku로 옮긴다. 그 뒤에 직접 고른 모델은 그대로 둔다.
            if (!prefs.getBoolean(MODEL_DEFAULT_MOVED, false)) {
                prefs.edit { putString("model", ClaudeLlmClient.MODEL_DEFAULT).putBoolean(MODEL_DEFAULT_MOVED, true) }
            }
            return prefs.getString("model", null)?.takeIf { it in ClaudeLlmClient.MODELS } ?: ClaudeLlmClient.MODEL_DEFAULT
        }
        set(value) = prefs.edit { putString("model", value).putBoolean(MODEL_DEFAULT_MOVED, true) }

    var micPath: MicPath
        get() = runCatching { MicPath.valueOf(prefs.getString("mic_path", null) ?: "AUTO") }.getOrDefault(MicPath.AUTO)
        set(value) = prefs.edit { putString("mic_path", value.name) }

    /** 자동 모드에서 '바로 듣기'가 이 폰에서 안 된다고 확인됐는지. */
    var directMicFailed: Boolean
        get() = prefs.getBoolean("direct_mic_failed", false)
        set(value) = prefs.edit { putBoolean("direct_mic_failed", value) }

    /** '바로 듣기'는 실패했는데 곧바로 듣기 화면으로는 들린 횟수. 여러 번 겹쳐야 이 폰에서 안 된다고 본다. */
    var directFailEvidence: Int
        get() = prefs.getInt("direct_fail_evidence", 0)
        set(value) = prefs.edit { putInt("direct_fail_evidence", value) }

    /** '바로 듣기'로 아무 소리도 못 들은 횟수(연속). 마이크가 조용히 막힌 경우를 가려내는 데 쓴다. */
    var directSilentCount: Int
        get() = prefs.getInt("direct_silent", 0)
        set(value) = prefs.edit { putInt("direct_silent", value) }

    /** 자동 모드에서 이 폰에서 마지막으로 된 인식 서비스(ComponentName 문자열). 0.1.2부터 새 키로 다시 판단한다. */
    var recognizer: String?
        get() = prefs.getString("recognizer_v2", null)
        set(value) = prefs.edit { putString("recognizer_v2", value) }

    var recognizerChoice: RecognizerChoice
        get() = enumOr("recognizer_choice", RecognizerChoice.AUTO)
        set(value) = prefs.edit {
            putString("recognizer_choice", value.name)
            remove("recognizer_v2") // 엔진을 바꿨으면 기억해 둔 것도 새로 판단한다
        }

    var endWait: EndWait
        get() = enumOr("end_wait", EndWait.NORMAL)
        set(value) = prefs.edit { putString("end_wait", value.name) }

    /** 듣기를 시작할 때 짧은 알림음을 낸다(언제 말하면 되는지 알 수 있게). */
    var listenTone: Boolean
        get() = prefs.getBoolean("listen_tone", true)
        set(value) = prefs.edit { putBoolean("listen_tone", value) }

    /** 내 단어장: `잘못 들린 말 = 바른 말`, 또는 자주 쓰는 이름만 한 줄에 하나. */
    var dictionary: List<String>
        get() = prefs.getString("dictionary", "").orEmpty().lines()
        set(value) = prefs.edit { putString("dictionary", value.joinToString("\n").trim()) }

    /** 읽는 속도(1.0 = 보통). */
    var ttsRate: Float
        get() = prefs.getFloat("tts_rate", 1.0f).coerceIn(TTS_MIN, TTS_MAX)
        set(value) = prefs.edit { putFloat("tts_rate", value.coerceIn(TTS_MIN, TTS_MAX)) }

    /** 목소리 높낮이(1.0 = 보통, 낮을수록 굵은 목소리). */
    var ttsPitch: Float
        get() = prefs.getFloat("tts_pitch", 1.0f).coerceIn(TTS_MIN, TTS_MAX)
        set(value) = prefs.edit { putFloat("tts_pitch", value.coerceIn(TTS_MIN, TTS_MAX)) }

    /** 고른 목소리 이름(TTS 엔진의 Voice.name). null이면 엔진 기본. */
    var ttsVoice: String?
        get() = prefs.getString("tts_voice", null)
        set(value) = prefs.edit { putString("tts_voice", value) }

    var showBubble: Boolean
        get() = prefs.getBoolean("show_bubble", true)
        set(value) = prefs.edit { putBoolean("show_bubble", value) }

    /** 결과를 소리 내어 읽을지. 꺼도 화면 위 글자로는 보여 준다. */
    var speak: Boolean
        get() = prefs.getBoolean("speak", true)
        set(value) = prefs.edit { putBoolean("speak", value) }

    /** 말로 시킨 명령이 끝나면 버튼을 다시 누르지 않아도 이어서 듣는다(조용하면 끝). */
    var followUp: Boolean
        get() = prefs.getBoolean("follow_up", true)
        set(value) = prefs.edit { putBoolean("follow_up", value) }

    /** 이어 듣기를 저절로 끝내지 않는다. ‘종료’라고 하거나 버튼을 누르거나 화면을 끌 때까지 계속 듣는다. */
    var untilClosed: Boolean
        get() = prefs.getBoolean("until_closed", true)
        set(value) = prefs.edit { putBoolean("until_closed", value) }

    /** 자동 스크롤 간격(초). "더 빠르게"·"더 느리게"로 바꾼 값을 기억한다. */
    var scrollSeconds: Int
        get() = prefs.getInt("scroll_seconds", 5).coerceIn(1, 60)
        set(value) = prefs.edit { putInt("scroll_seconds", value.coerceIn(1, 60)) }

    /** "갤럭시"라고 부르면 버튼을 누르지 않아도 듣기 시작한다(화면이 켜져 있는 동안 마이크를 계속 듣는다). */
    var wakeWord: Boolean
        get() = prefs.getBoolean("wake_word", false)
        set(value) = prefs.edit { putBoolean("wake_word", value) }

    var wakeSensitivity: WakeSensitivity
        get() = enumOr("wake_sensitivity", WakeSensitivity.NORMAL)
        set(value) = prefs.edit { putString("wake_sensitivity", value.name) }

    /** 호출어 시험에서 "이렇게 들려도 호출어"라고 더한 말(한 줄에 하나). */
    var wakeExtra: List<String>
        get() = lines("wake_extra")
        set(value) = prefs.edit { putString("wake_extra", value.map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("\n")) }

    /** 음악·영상이 나오는 중에도 명령이 끝난 뒤 이어서 들을지(듣는 동안 소리가 멈춘다). */
    var followUpOverMusic: Boolean
        get() = prefs.getBoolean("follow_up_music", false)
        set(value) = prefs.edit { putBoolean("follow_up_music", value) }

    /** 앱이 말하는 도중에도 마이크를 열어, 사용자가 말하면 읽기를 멈추고 바로 듣는다. */
    var bargeIn: Boolean
        get() = prefs.getBoolean("barge_in", true)
        set(value) = prefs.edit { putBoolean("barge_in", value) }

    var maxSteps: Int
        get() = prefs.getInt("max_steps", 25).coerceIn(MIN_STEPS, MAX_STEPS)
        set(value) = prefs.edit { putInt("max_steps", value.coerceIn(MIN_STEPS, MAX_STEPS)) }

    /** 사용자가 추가로 차단한 앱(앱 이름 또는 패키지 이름, 한 줄에 하나). */
    var extraBlocked: List<String>
        get() = lines("extra_blocked")
        set(value) = prefs.edit { putString("extra_blocked", value.joinToString("\n")) }

    /** 사용자가 차단에서 뺀 앱. */
    var allowed: List<String>
        get() = lines("allowed")
        set(value) = prefs.edit { putString("allowed", value.joinToString("\n")) }

    /** 앱이 '접근성에 중요하지 않다'고 표시한 요소까지 읽을지(일부 앱에서 버튼이 안 보일 때 켠다). */
    var includeHidden: Boolean
        get() = prefs.getBoolean("include_hidden", false)
        set(value) = prefs.edit { putBoolean("include_hidden", value) }

    var bubbleX: Int
        get() = prefs.getInt("bubble_x", -1)
        set(value) = prefs.edit { putInt("bubble_x", value) }

    var bubbleY: Int
        get() = prefs.getInt("bubble_y", -1)
        set(value) = prefs.edit { putInt("bubble_y", value) }

    fun blockedApps() = BlockedApps(extraBlocked, allowed, app.packageName)

    /** 자주 쓰는 동작(이름 붙인 명령 묶음). */
    var shortcuts: List<Shortcut>
        get() = Shortcuts.decode(prefs.getString("shortcuts", null))
        set(value) = prefs.edit { putString("shortcuts", Shortcuts.encode(value)) }

    /** 글로 된 화면만으로 알 수 없을 때 화면 사진을 찍어 Claude에게 보여 줄지. */
    var screenPhotos: Boolean
        get() = prefs.getBoolean("screen_photos", true)
        set(value) = prefs.edit { putBoolean("screen_photos", value) }

    fun agentConfig() = AgentConfig(maxSteps = maxSteps, maxLooks = if (screenPhotos) AgentConfig().maxLooks else 0)

    private inline fun <reified T : Enum<T>> enumOr(key: String, default: T): T =
        prefs.getString(key, null)?.let { name -> enumValues<T>().firstOrNull { it.name == name } } ?: default

    private fun lines(key: String): List<String> =
        prefs.getString(key, "").orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }

    companion object {
        private const val MODEL_DEFAULT_MOVED = "model_default_haiku"
        const val MIN_STEPS = 5
        const val MAX_STEPS = 60
        const val TTS_MIN = 0.5f
        const val TTS_MAX = 2.0f
    }
}
