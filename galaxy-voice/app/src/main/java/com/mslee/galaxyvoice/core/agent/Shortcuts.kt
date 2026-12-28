package com.mslee.galaxyvoice.core.agent

/**
 * 자주 쓰는 동작: 이름을 붙인 명령 묶음("출근" → "카톡 열어", "볼륨 올려").
 * 이름을 말하면 적어 둔 명령을 차례로 실행한다. 각 명령은 평소처럼 처리되므로
 * 보내기·결제·삭제·통화 확인은 그대로 거친다.
 */
data class Shortcut(val name: String, val steps: List<String>)

object Shortcuts {
    const val MAX_STEPS = 10
    const val MAX_NAME = 20
    const val MAX_STEP = 80

    /** 말한 문장이 어떤 묶음의 이름인지. "출근", "출근 실행해 줘", "출근 모드 시작"처럼 이름 뒤에 실행하라는 말만 붙어도 된다. */
    fun match(raw: String, all: List<Shortcut>): Shortcut? {
        val said = norm(raw)
        if (said.isEmpty()) return null
        return all.firstOrNull { s ->
            val name = norm(s.name)
            name.isNotEmpty() && (said == name || (said.startsWith(name) && RUN_TAIL.matches(said.removePrefix(name))))
        }
    }

    /**
     * 저장하기 전에 확인한다. 문제가 없으면 null, 있으면 사용자에게 보여 줄 이유.
     * @param others 이미 있는 다른 묶음(이름이 겹치는지 본다).
     */
    fun problem(name: String, steps: List<String>, others: List<Shortcut>): String? {
        val n = name.trim()
        val cleanSteps = steps.map { it.trim() }.filter { it.isNotEmpty() }
        return when {
            n.isEmpty() -> "이름을 적어 주세요."
            n.length > MAX_NAME -> "이름은 ${MAX_NAME}자까지 쓸 수 있습니다."
            n.contains('\t') || n.contains('\n') -> "이름에 줄바꿈은 쓸 수 없습니다."
            others.any { norm(it.name) == norm(n) } -> "같은 이름의 동작이 이미 있습니다."
            cleanSteps.isEmpty() -> "실행할 명령을 한 줄에 하나씩 적어 주세요."
            cleanSteps.size > MAX_STEPS -> "명령은 ${MAX_STEPS}개까지 넣을 수 있습니다."
            cleanSteps.any { it.length > MAX_STEP } -> "명령 한 줄은 ${MAX_STEP}자까지 쓸 수 있습니다."
            cleanSteps.any { s -> others.any { norm(it.name) == norm(s) } || norm(s) == norm(n) } ->
                "다른 동작의 이름은 명령으로 넣을 수 없습니다."
            else -> null
        }
    }

    /** 저장 형식: 한 줄에 묶음 하나, 이름과 명령들을 탭으로 나눈다. */
    fun encode(all: List<Shortcut>): String =
        all.joinToString("\n") { s -> (listOf(s.name) + s.steps).joinToString("\t") { it.replace('\t', ' ').replace('\n', ' ') } }

    fun decode(text: String?): List<Shortcut> =
        text.orEmpty().lines().mapNotNull { line ->
            val parts = line.split('\t').map { it.trim() }
            val name = parts.firstOrNull().orEmpty()
            val steps = parts.drop(1).filter { it.isNotEmpty() }
            if (name.isEmpty() || steps.isEmpty()) null else Shortcut(name, steps.take(MAX_STEPS))
        }

    private fun norm(s: String): String = FastCommands.clean(s).replace(" ", "").lowercase()

    private val RUN_TAIL = Regex("^(?:모드)?(?:을|를)?(?:실행|시작|켜|해|돌려|해줘|실행해|시작해)?(?:줘|줘요|주세요|해)?$")
}
