package com.mslee.galaxyvoice.core.screen

/** 화면 좌표(픽셀). */
data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val isEmpty: Boolean get() = width <= 0 || height <= 0

    fun contains(x: Int, y: Int): Boolean = x in left until right && y in top until bottom

    fun intersects(other: Bounds): Boolean =
        left < other.right && other.left < right && top < other.bottom && other.top < bottom
}

/**
 * 화면 요소 하나. 안드로이드의 AccessibilityNodeInfo를 감싸는 얇은 창구로,
 * 이 인터페이스 덕분에 화면 해석 로직을 폰 없이 테스트할 수 있다.
 */
interface UiNode {
    val className: String?
    /** 실제 글자. 입력칸이 비어 힌트만 보일 때는 null. */
    val text: String?
    val contentDescription: String?
    val hint: String?
    /** 리소스 id 전체(예: com.kakao.talk:id/send). 없으면 null. */
    val viewId: String?
    val isClickable: Boolean
    val isLongClickable: Boolean
    val isEditable: Boolean
    val isScrollable: Boolean
    val isCheckable: Boolean
    val isChecked: Boolean
    val isSelected: Boolean
    val isEnabled: Boolean
    val isPassword: Boolean
    val isVisible: Boolean
    val bounds: Bounds
    val children: List<UiNode>
}
