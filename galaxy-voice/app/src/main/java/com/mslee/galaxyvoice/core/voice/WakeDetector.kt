package com.mslee.galaxyvoice.core.voice

/**
 * 마이크 소리를 조각(약 0.03초)마다 받아, 조용하다가 시작된 말의 첫머리가 "갤럭시"인지 가려낸다.
 * 말소리인지는 바깥(VAD)에서 조각마다 알려 주고, 글로 받아 적는 일도 바깥([transcribe])에 맡긴다.
 * 그래서 이 클래스는 폰 없이도 시험할 수 있다.
 *
 * 인식기는 말이 들릴 때만, 말 한 덩어리에 한두 번만 돈다(배터리):
 *  - 짧은 말(2.2초 안에 끝남): 끝난 뒤 한 번 받아 적는다.
 *  - 긴 말: 앞 2.2초만 먼저 받아 적어 본다. 호출어로 시작하지 않으면 그 말은 끝날 때까지 흘려보낸다.
 *    호출어로 시작하면 말이 끝날 때까지 모아서 한 번 더 받아 적는다("갤럭시 카톡 열어 줘").
 *  - "갤럭시"만 부르고 잠깐 쉰 경우: 0.4초쯤 더 기다려 본다. 그 사이에 말을 이으면("갤럭시, … 카톡 열어 줘")
 *    그 말까지 받아 적어 함께 넘긴다. 이렇게 하지 않으면 듣기 시작 알림음과 겹쳐 명령의 앞부분이 잘린다.
 *
 * @param onHeard 받아 적을 때마다 알린다(호출어 시험 화면·진단용). 둘째 값은 호출어로 인정했는지.
 */
class WakeDetector(
    private val transcribe: (FloatArray) -> String,
    private val matcher: () -> WakeMatcher,
    private val onHeard: (text: String, matched: Boolean) -> Unit = { _, _ -> },
) {
    /** @property name 호출어로 들린 말 @property rest 뒤에 이어진 말(없으면 빈 글) @property text 받아 적은 전체 */
    data class Wake(val name: String, val rest: String, val text: String)

    private enum class State { IDLE, SPEECH, TAIL, SKIP, AFTER, COMMAND }

    private var state = State.IDLE
    private val preRoll = ArrayDeque<FloatArray>()
    private val frames = ArrayList<FloatArray>()
    private var speechFrames = 0
    private var quiet = 0
    private var prefixHit: WakeMatcher.Hit? = null

    /** 이름만 부른 것으로 알아들은 뒤, 뒷말이 이어지는지 잠깐 기다리는 동안 들고 있는 것. */
    private var named: Wake? = null

    fun reset() {
        state = State.IDLE
        preRoll.clear()
        frames.clear()
        speechFrames = 0
        quiet = 0
        prefixHit = null
        named = null
    }

    /** 소리 한 조각을 넣는다. 호출어를 알아들었으면 [Wake]를 돌려주고 처음 상태로 돌아간다. */
    fun feed(frame: FloatArray, speech: Boolean): Wake? {
        when (state) {
            State.IDLE -> {
                if (speech) {
                    frames.clear()
                    frames.addAll(preRoll)
                    preRoll.clear()
                    frames += frame
                    speechFrames = 1
                    quiet = 0
                    state = State.SPEECH
                } else {
                    preRoll.addLast(frame)
                    if (preRoll.size > PRE_ROLL) preRoll.removeFirst()
                }
            }
            State.SPEECH -> {
                collect(frame, speech)
                when {
                    quiet >= END_QUIET -> {
                        val hit = if (speechFrames >= MIN_SPEECH) hear(audio()) else null
                        // 방금 지나간 조용한 조각들은 버리지 않는다. 말소리 감지가 조금 늦게 알려 주므로,
                        // 바로 이어진 다음 말의 첫머리가 이 안에 들어 있을 수 있다.
                        val tail = frames.takeLast(minOf(quiet, PRE_ROLL))
                        reset()
                        preRoll.addAll(tail)
                        if (hit != null) {
                            val wake = Wake(hit.first.name, hit.first.rest, hit.second)
                            if (wake.rest.isNotEmpty()) return wake
                            named = wake
                            state = State.AFTER
                        }
                    }
                    // 말이 이어지는 중일 때만 앞부분을 먼저 받아 적는다(막 끝나 가는 말은 끝난 뒤 한 번에).
                    frames.size >= PREFIX && quiet == 0 -> {
                        val hit = hear(audio())?.first
                        if (hit == null) {
                            frames.clear()
                            state = State.SKIP
                        } else {
                            prefixHit = hit
                            state = State.TAIL
                        }
                    }
                }
            }
            State.TAIL -> {
                collect(frame, speech)
                if (quiet >= TAIL_QUIET || frames.size >= MAX_FRAMES) {
                    val first = prefixHit!!
                    val whole = hear(audio())
                    reset()
                    // 전체를 다시 받아 적었을 때 첫머리가 흐트러졌으면, 뒷말은 버리고 부른 것만 인정한다(다시 묻게 된다).
                    return if (whole != null) Wake(whole.first.name, whole.first.rest, whole.second) else Wake(first.name, "", first.name)
                }
            }
            State.AFTER -> {
                if (speech) {
                    frames.addAll(preRoll)
                    preRoll.clear()
                    frames += frame
                    speechFrames = 1
                    quiet = 0
                    state = State.COMMAND
                } else {
                    preRoll.addLast(frame)
                    if (preRoll.size > PRE_ROLL) preRoll.removeFirst()
                    if (++quiet >= GRACE) return named.also { reset() }
                }
            }
            State.COMMAND -> {
                collect(frame, speech)
                if (quiet >= TAIL_QUIET || frames.size >= MAX_FRAMES) {
                    val wake = named!!
                    val said = transcribe(audio()).trim()
                    reset()
                    if (said.isNotEmpty()) onHeard(said, true)
                    val rest = said.split(SPACE).map(WakeMatcher::clean).filter { it.isNotEmpty() }.joinToString(" ")
                    return wake.copy(rest = rest, text = "${wake.text} $said".trim())
                }
            }
            State.SKIP -> {
                quiet = if (speech) 0 else quiet + 1
                if (quiet >= END_QUIET) reset()
            }
        }
        return null
    }

    private fun collect(frame: FloatArray, speech: Boolean) {
        frames += frame
        if (speech) {
            speechFrames++
            quiet = 0
        } else {
            quiet++
        }
    }

    /** 모은 소리. 끝의 조용한 부분은 조금만 남긴다. */
    private fun audio(): FloatArray {
        val keep = frames.size - (quiet - KEEP_QUIET).coerceAtLeast(0)
        val out = FloatArray(frames.take(keep).sumOf { it.size })
        var at = 0
        for (i in 0 until keep) {
            frames[i].copyInto(out, at)
            at += frames[i].size
        }
        return out
    }

    private fun hear(samples: FloatArray): Pair<WakeMatcher.Hit, String>? {
        val text = transcribe(samples).trim()
        if (text.isEmpty()) return null
        val hit = matcher().match(text)
        onHeard(text, hit != null)
        return hit?.let { it to text }
    }

    companion object {
        /** 조각 하나의 길이(표본 수). 16kHz에서 0.032초. */
        const val FRAME = 512
        const val SAMPLE_RATE = 16000

        /** 말소리 감지는 말이 조금 이어진 뒤에야 알려 준다. 그 전의 소리를 이만큼 붙여 첫소리를 살린다. 약 0.6초. */
        private const val PRE_ROLL = 20

        /** 이만큼 조용하면 말이 끝난 것으로 본다. 약 0.5초. */
        private const val END_QUIET = 16

        /** 호출어 뒤에 명령이 이어질 때는 조금 더 기다린다. 약 0.7초. */
        private const val TAIL_QUIET = 22
        private const val KEEP_QUIET = 6

        /** 이름만 부른 뒤 뒷말이 이어지는지 기다리는 시간. 약 0.4초(말이 끝났다고 본 0.5초에 더해서). */
        private const val GRACE = 13
        private val SPACE = Regex("\\s+")

        /** 말소리로 잡힌 조각이 이보다 적으면 받아 적지 않는다(딸깍 소리 등). */
        private const val MIN_SPEECH = 3

        /** 긴 말은 앞의 이만큼(약 2.2초)만 먼저 받아 적어 본다. */
        private const val PREFIX = 69

        /** 호출어 뒤의 명령은 여기까지만 모은다. 약 8초. */
        private const val MAX_FRAMES = 250
    }
}
