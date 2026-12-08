package com.mslee.galaxyvoice.core.screen

/**
 * 접근성 노드 트리를 번호 붙은 요소 목록으로 바꾼다.
 *
 * 규칙
 * - 보이지 않거나 화면 밖인 노드는 뺀다.
 * - 누를 수 있는 묶음(예: 채팅 목록의 한 줄)은 안쪽 글을 모아 한 요소로 만든다.
 * - 비밀번호 칸은 값을 절대 담지 않는다.
 */
class ScreenReader(
    private val maxElements: Int = 140,
    private val maxLabel: Int = 80,
) {
    fun read(root: UiNode?, packageName: String, appLabel: String, screen: Bounds? = null): ScreenSnapshot {
        if (root == null) return ScreenSnapshot.unreadable(packageName, appLabel)
        val out = ArrayList<Element>()
        var truncated = false

        fun add(role: Role, label: String, node: UiNode, value: String? = null, masked: Boolean = false) {
            if (out.size >= maxElements) {
                truncated = true
                return
            }
            out += Element(out.size + 1, role, label, node, value, masked)
        }

        fun walk(node: UiNode, absorbed: Boolean) {
            if (truncated) return
            if (!node.isVisible || node.bounds.isEmpty) return
            if (screen != null && !node.bounds.intersects(screen)) return
            val own = ownLabel(node)
            val actionable = node.isClickable || node.isLongClickable || node.isCheckable
            when {
                node.isEditable || node.isPassword -> {
                    val name = clean(node.hint) ?: clean(node.contentDescription) ?: idName(node) ?: ""
                    if (node.isPassword) {
                        add(Role.INPUT, name.ifEmpty { "비밀번호" }, node, value = null, masked = true)
                    } else {
                        add(Role.INPUT, name, node, value = clean(node.text))
                    }
                }
                actionable -> {
                    val parts = LinkedHashSet<String>()
                    own?.let { parts += it }
                    collectInner(node, parts)
                    val label = join(parts).ifEmpty { idName(node)?.let { "이름 없음, id: $it" } ?: "" }
                    add(roleOf(node, clickable = true), label, node)
                    node.children.forEach { walk(it, absorbed = true) }
                }
                node.isScrollable -> {
                    add(Role.SCROLL, own ?: "", node)
                    node.children.forEach { walk(it, absorbed) }
                }
                own != null && !absorbed -> {
                    add(roleOf(node, clickable = false), own, node)
                    node.children.forEach { walk(it, absorbed = false) }
                }
                else -> node.children.forEach { walk(it, absorbed) }
            }
        }

        walk(root, absorbed = false)
        return ScreenSnapshot(packageName, appLabel, out, truncated = truncated)
    }

    /** 누를 수 있는 묶음 안쪽의 글을 모은다. 안쪽에 또 누를 수 있는 것이 있으면 그쪽은 따로 나열되므로 건너뛴다. */
    private fun collectInner(node: UiNode, into: MutableSet<String>) {
        for (child in node.children) {
            if (into.size >= MAX_PARTS) return
            if (!child.isVisible) continue
            if (child.isClickable || child.isEditable || child.isCheckable || child.isPassword) continue
            ownLabel(child)?.let { into += it }
            collectInner(child, into)
        }
    }

    private fun ownLabel(node: UiNode): String? =
        if (node.isPassword) null else clean(node.text) ?: clean(node.contentDescription)

    private fun join(parts: Collection<String>): String {
        val joined = parts.joinToString(" · ")
        return if (joined.length > maxLabel + 40) joined.take(maxLabel + 40) + "…" else joined
    }

    private fun clean(raw: String?): String? {
        if (raw == null) return null
        val s = raw.replace(WHITESPACE, " ").trim()
        if (s.isEmpty()) return null
        return if (s.length > maxLabel) s.take(maxLabel) + "…" else s
    }

    private fun idName(node: UiNode): String? =
        node.viewId?.substringAfterLast('/')?.takeIf { it.isNotBlank() }

    private fun roleOf(node: UiNode, clickable: Boolean): Role {
        val cls = node.className?.substringAfterLast('.') ?: ""
        return when {
            cls.contains("Switch") || cls.contains("ToggleButton") -> Role.SWITCH
            node.isCheckable || cls.contains("CheckBox") || cls.contains("RadioButton") -> Role.CHECK
            cls.contains("Tab") -> Role.TAB
            cls.contains("Button") -> Role.BUTTON
            cls.contains("Image") -> if (clickable) Role.BUTTON else Role.IMAGE
            cls.contains("TextView") || cls == "Text" -> if (clickable) Role.BUTTON else Role.TEXT
            clickable -> Role.ITEM
            else -> Role.TEXT
        }
    }

    private companion object {
        const val MAX_PARTS = 6
        val WHITESPACE = Regex("\\s+")
    }
}
