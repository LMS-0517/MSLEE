package com.mslee.galaxyvoice.core.screen

import com.mslee.galaxyvoice.core.voice.Hangul

enum class Role(val label: String) {
    BUTTON("버튼"),
    INPUT("입력칸"),
    CHECK("체크"),
    SWITCH("스위치"),
    TAB("탭"),
    ITEM("항목"),
    TEXT("글"),
    IMAGE("이미지"),
    SCROLL("스크롤 영역"),
}

/** 번호가 붙은 화면 요소. 번호는 이 스냅샷 안에서만 유효하다. */
data class Element(
    val id: Int,
    val role: Role,
    val label: String,
    val node: UiNode,
    /** 입력칸의 현재 값. 비밀번호 칸이면 항상 null. */
    val value: String? = null,
    /** 비밀번호 칸: 내용을 가리고 입력 대상에서도 뺀다. */
    val masked: Boolean = false,
) {
    val editable: Boolean get() = role == Role.INPUT && !masked
    val scrollable: Boolean get() = node.isScrollable
}

/** 한 시점의 화면을 글로 옮긴 것. Claude에게는 [render] 결과만 보낸다. */
data class ScreenSnapshot(
    val packageName: String,
    val appLabel: String,
    val elements: List<Element>,
    /** 차단 목록 앱이라 내용을 읽지 않은 화면. */
    val blocked: Boolean = false,
    /** 요소가 너무 많아 뒤쪽을 잘랐다. */
    val truncated: Boolean = false,
    val note: String? = null,
) {
    fun element(id: Int): Element? = elements.firstOrNull { it.id == id }

    /**
     * 앞서 다른 스냅샷에서 본 [old]와 같은 요소(같은 종류·글자·식별자)를 이 화면에서 찾는다.
     * 같은 번호에 있으면 그것을, 아니면 화면에 하나뿐일 때만 그것을 돌려준다.
     * 앱이 같은지는 부르는 쪽에서 따로 확인한다.
     */
    fun findSame(old: Element): Element? {
        if (blocked) return null
        fun same(e: Element) =
            e.role == old.role && e.label == old.label && e.node.viewId == old.node.viewId && e.masked == old.masked
        element(old.id)?.takeIf(::same)?.let { return it }
        return elements.filter(::same).singleOrNull()
    }

    /**
     * 사용자가 말한 글자로 누를 버튼을 찾는다("전송 눌러" → "전송" 버튼).
     * 글자가 똑같은 것이 하나면 그것을, 없으면 글자를 포함하는 것이 하나뿐일 때만 그것을 돌려준다.
     * 여럿이거나 없으면 null(애매하면 누르지 않는다).
     */
    fun findByLabel(spoken: String): Element? {
        if (blocked) return null
        val query = normalizeLabel(spoken)
        if (query.isEmpty()) return null
        val candidates = elements.filter { e ->
            !e.masked && e.role != Role.INPUT && e.role != Role.SCROLL &&
                (e.node.isClickable || e.node.isCheckable || e.role != Role.TEXT && e.role != Role.IMAGE) &&
                e.node.isEnabled
        }
        val exact = candidates.filter { normalizeLabel(it.label) == query }
        if (exact.isNotEmpty()) return exact.singleOrNull()
        val containing = candidates.filter { normalizeLabel(it.label).contains(query) }
        if (containing.isNotEmpty()) return containing.singleOrNull()
        // 잘못 들린 이름("이민성" → 이민승)은 소리가 가장 가까운 것 하나가 분명할 때만 고른다.
        return Hangul.closest(spoken, candidates, partial = true) { listOf(it.label) }
    }

    fun render(): String = buildString {
        append("앱: ").append(appLabel.ifBlank { packageName })
        if (packageName.isNotBlank() && packageName != appLabel) append(" (").append(packageName).append(')')
        append('\n')
        if (blocked) {
            append("(이 앱은 금융·인증 등 차단 목록에 있어 화면을 읽지 않습니다. 조작할 수 없습니다.)")
            return@buildString
        }
        note?.let { append('(').append(it).append(")\n") }
        if (elements.isEmpty()) {
            append("(읽을 수 있는 요소가 없습니다.)")
            return@buildString
        }
        for (e in elements) {
            append('[').append(e.id).append("] ").append(e.role.label)
            if (e.label.isNotEmpty()) append(" \"").append(e.label).append('"')
            val flags = flagsOf(e)
            if (flags.isNotEmpty()) append(" (").append(flags.joinToString(", ")).append(')')
            append('\n')
        }
        if (truncated) append("(요소가 많아 일부만 표시했습니다. 스크롤하면 나머지가 보입니다.)\n")
    }.trimEnd()

    private fun flagsOf(e: Element): List<String> {
        val n = e.node
        val flags = ArrayList<String>(3)
        if (e.masked) {
            flags += "비밀번호 칸: 가려짐, 입력 불가"
        } else if (e.role == Role.INPUT) {
            flags += if (e.value.isNullOrEmpty()) "비어 있음" else "현재 값: \"${e.value}\""
        }
        if (n.isCheckable) flags += if (n.isChecked) "켜짐" else "꺼짐"
        if (n.isSelected) flags += "선택됨"
        if (!n.isEnabled) flags += "비활성"
        if (e.role != Role.SCROLL && n.isScrollable) flags += "스크롤 가능"
        return flags
    }

    companion object {
        private val LABEL_SKIP = Regex("[\\s\\p{Punct}·…‘’“”「」]+")

        /** 버튼 글자 비교용: 띄어쓰기·문장부호를 빼고 소문자로. */
        fun normalizeLabel(text: String): String = text.lowercase().replace(LABEL_SKIP, "")

        fun blocked(packageName: String, appLabel: String) =
            ScreenSnapshot(packageName, appLabel, emptyList(), blocked = true)

        fun unreadable(packageName: String = "", appLabel: String = "알 수 없음") =
            ScreenSnapshot(packageName, appLabel, emptyList(), note = "지금은 화면 정보를 읽을 수 없습니다")
    }
}
