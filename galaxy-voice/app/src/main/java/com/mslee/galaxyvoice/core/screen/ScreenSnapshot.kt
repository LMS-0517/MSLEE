package com.mslee.galaxyvoice.core.screen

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
        fun blocked(packageName: String, appLabel: String) =
            ScreenSnapshot(packageName, appLabel, emptyList(), blocked = true)

        fun unreadable(packageName: String = "", appLabel: String = "알 수 없음") =
            ScreenSnapshot(packageName, appLabel, emptyList(), note = "지금은 화면 정보를 읽을 수 없습니다")
    }
}
