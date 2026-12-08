package com.mslee.galaxyvoice.core.agent

import com.mslee.galaxyvoice.core.action.Device
import com.mslee.galaxyvoice.core.action.Direction
import kotlinx.coroutines.delay

/**
 * 명령이 끝난 뒤에도 뒤에서 계속 도는 일(연속 재생, 자동 스크롤). Claude를 부르지 않고 폰 안에서만 돈다.
 * 사용자가 말을 걸면 [run]이 취소되고(잠깐 멈춤), 대화가 끝나면 다시 [run]을 불러 이어서 한다.
 */
interface Routine {
    /** 상태창 제목. */
    val title: String

    /** 지금 하고 있는 일 한 줄. */
    val progress: String

    /** 끝날 때까지 돈다. 돌려주는 값은 끝난 까닭(화면에 보여 줄 한 문장). */
    suspend fun run(onProgress: (Routine) -> Unit = {}): String

    /** "더 빠르게"·"더 느리게". 바꿨으면 알려 줄 말, 속도가 없는 일이면 null. */
    fun pace(faster: Boolean): String? = null

    /** 뒤에서 도는 일이 있을 때 사용자가 한 말. */
    enum class Control { STOP, FASTER, SLOWER }

    companion object {
        private val SKIP = Regex("[\\s.!?~…,]+")
        private const val TAIL = "(?:해|해줘|해주세요|해봐|줘|주세요|요)?"
        private val STOP = Regex(
            "^(?:(?:자동|연속)?(?:스크롤|재생|넘기기|내리기)?(?:을|를|은|는|좀)?)?" +
                "(?:그만|그만해|그만둬|멈춰|멈춰줘|정지|중지|스톱|꺼|꺼줘|끄기|끝|취소|됐어|이제됐어)$TAIL$",
        )
        private val FASTER = Regex("^(?:좀|조금|더|좀더|조금더)*(?:빨리|빠르게|속도올려|속도높여|빨리빨리)(?:내려|넘겨|스크롤)?$TAIL$")
        private val SLOWER = Regex("^(?:좀|조금|더|좀더|조금더|너무빨라)*(?:느리게|천천히|속도내려|속도낮춰|속도줄여)(?:내려|넘겨|스크롤)?$TAIL$|^너무빨라$TAIL$")

        /** 뒤에서 도는 일이 있을 때만 쓴다. 그 일을 다루는 말이 아니면 null(평소 명령으로 처리). */
        fun control(raw: String): Control? {
            val tight = FastCommands.stripWakeName(raw).replace(SKIP, "")
            return when {
                tight.isEmpty() -> null
                STOP.matches(tight) -> Control.STOP
                FASTER.matches(tight) -> Control.FASTER
                SLOWER.matches(tight) -> Control.SLOWER
                else -> null
            }
        }
    }
}

/**
 * 자동 스크롤. 정해 둔 간격마다 화면을 조금씩 넘긴다. 화면 내용을 읽지 않고 손가락 동작만 보내므로,
 * 캡처와 글 읽기를 막아 둔 앱(웹소설·만화 뷰어)에서도 된다.
 */
class AutoScroll(
    private val device: Device,
    private val packageName: String,
    private val direction: Direction,
    seconds: Int,
    /** 한 번에 넘기는 양(화면의 몇 %). */
    private val percent: Int = DEFAULT_PERCENT,
) : Routine {
    /** 넘기는 간격(초). "더 빠르게"·"더 느리게"로 바뀐다. */
    var seconds: Int = seconds.coerceIn(MIN_SECONDS, MAX_SECONDS)
        private set

    private var moves = 0

    override val title: String get() = "자동 스크롤"
    override val progress: String get() = "${seconds}초마다 넘기는 중"

    override fun pace(faster: Boolean): String {
        val next = if (faster) seconds * 2 / 3 else seconds * 3 / 2 + 1
        seconds = next.coerceIn(MIN_SECONDS, MAX_SECONDS)
        return "${seconds}초마다 넘기겠습니다."
    }

    override suspend fun run(onProgress: (Routine) -> Unit): String {
        onProgress(this)
        var same = 0
        while (moves < MAX_MOVES) {
            // 간격은 도는 중에도 바뀔 수 있어 1초씩 끊어 기다린다.
            var waited = 0
            while (waited < seconds) {
                delay(1000)
                waited++
            }
            val before = device.snapshot()
            if (before.blocked || (before.packageName.isNotEmpty() && before.packageName != packageName)) {
                return "다른 화면으로 넘어가 자동 스크롤을 마칩니다."
            }
            val r = device.glide(direction, percent)
            if (!r.ok) return "화면을 넘기지 못해 자동 스크롤을 마칩니다."
            moves++
            device.awaitSettle()
            // 글을 읽을 수 있는 화면이면 끝에 닿았는지 안다(넘겨도 그대로). 읽을 수 없는 화면은 멈추라고 할 때까지 돈다.
            if (before.elements.isNotEmpty()) {
                val after = device.snapshot()
                same = if (after.render() == before.render()) same + 1 else 0
                if (same >= END_REPEATS) return "끝까지 내려와 자동 스크롤을 마칩니다."
            }
        }
        return "오래 넘겨서 자동 스크롤을 마칩니다."
    }

    companion object {
        const val DEFAULT_SECONDS = 5
        const val DEFAULT_PERCENT = 45
        const val MIN_SECONDS = 1
        const val MAX_SECONDS = 60
        const val END_REPEATS = 3
        const val MAX_MOVES = 2000
    }
}
