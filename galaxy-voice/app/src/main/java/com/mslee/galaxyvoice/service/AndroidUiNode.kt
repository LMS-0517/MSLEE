package com.mslee.galaxyvoice.service

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.mslee.galaxyvoice.core.screen.Bounds
import com.mslee.galaxyvoice.core.screen.UiNode

/** 접근성 서비스가 주는 화면 요소(AccessibilityNodeInfo)를 [UiNode]로 감싼다. */
class AndroidUiNode(val info: AccessibilityNodeInfo) : UiNode {
    override val className: String? get() = info.className?.toString()

    /** 입력칸이 비어 힌트만 보일 때 안드로이드는 힌트를 text로 주므로, 그때는 글자가 없는 것으로 본다. */
    override val text: String? get() = if (info.isShowingHintText) null else info.text?.toString()

    override val contentDescription: String? get() = info.contentDescription?.toString()

    override val hint: String?
        get() = info.hintText?.toString() ?: if (info.isShowingHintText) info.text?.toString() else null

    override val viewId: String? get() = info.viewIdResourceName
    override val isClickable: Boolean get() = info.isClickable
    override val isLongClickable: Boolean get() = info.isLongClickable
    override val isEditable: Boolean get() = info.isEditable
    override val isScrollable: Boolean get() = info.isScrollable
    override val isCheckable: Boolean get() = info.isCheckable

    @Suppress("DEPRECATION")
    override val isChecked: Boolean get() = info.isChecked

    override val isSelected: Boolean get() = info.isSelected
    override val isEnabled: Boolean get() = info.isEnabled
    override val isPassword: Boolean get() = info.isPassword
    override val isVisible: Boolean get() = info.isVisibleToUser

    override val bounds: Bounds by lazy(LazyThreadSafetyMode.NONE) {
        val r = Rect()
        info.getBoundsInScreen(r)
        Bounds(r.left, r.top, r.right, r.bottom)
    }

    override val children: List<UiNode> by lazy(LazyThreadSafetyMode.NONE) {
        val count = info.childCount
        val list = ArrayList<UiNode>(count)
        for (i in 0 until count) {
            // 화면이 바뀌는 중에는 자식을 못 가져올 수 있다. 그 요소만 건너뛴다.
            val child = try {
                info.getChild(i)
            } catch (e: Exception) {
                null
            }
            if (child != null) list += AndroidUiNode(child)
        }
        list
    }
}
