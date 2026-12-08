package com.mslee.galaxyvoice

import com.mslee.galaxyvoice.core.screen.Bounds
import com.mslee.galaxyvoice.core.screen.Role
import com.mslee.galaxyvoice.core.screen.ScreenReader
import com.mslee.galaxyvoice.core.screen.ScreenSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenReaderTest {

    @Test
    fun `요소에 번호와 종류를 붙여 글로 옮긴다`() {
        val s = screenOf(
            "com.kakao.talk", "카카오톡",
            icon(desc = "검색"),
            group(label("김과장"), label("내일 봐요"), clickable = true),
            input(hint = "메시지 입력"),
            label("안내 문구"),
        )
        assertEquals(
            """
            앱: 카카오톡 (com.kakao.talk)
            [1] 버튼 "검색"
            [2] 항목 "김과장 · 내일 봐요"
            [3] 입력칸 "메시지 입력" (비어 있음)
            [4] 글 "안내 문구"
            """.trimIndent(),
            s.render(),
        )
        assertEquals(Role.ITEM, s.element(2)!!.role)
        assertTrue(s.element(3)!!.editable)
        assertNull(s.element(9))
    }

    @Test
    fun `누를 수 있는 묶음 안의 글은 따로 나열하지 않는다`() {
        val s = screenOf("p", "앱", group(label("제목"), label("설명"), clickable = true))
        assertEquals(1, s.elements.size)
        assertEquals("제목 · 설명", s.elements[0].label)
    }

    @Test
    fun `묶음 안에 또 누를 수 있는 것이 있으면 그것은 따로 번호를 받는다`() {
        val s = screenOf("p", "앱", group(label("상품"), button("삭제"), clickable = true))
        assertEquals(listOf("상품", "삭제"), s.elements.map { it.label })
    }

    @Test
    fun `비밀번호 칸의 내용은 절대 담지 않는다`() {
        val s = screenOf("p", "앱", input(hint = "아이디", text = "mslee"), password(text = "hunter2"))
        val text = s.render()
        assertFalse(text.contains("hunter2"))
        assertTrue(text.contains("비밀번호 칸: 가려짐"))
        assertTrue(text.contains("현재 값: \"mslee\""))
        val pw = s.elements[1]
        assertTrue(pw.masked)
        assertNull(pw.value)
        assertFalse(pw.editable)
    }

    @Test
    fun `보이지 않거나 화면 밖인 요소는 뺀다`() {
        val root = group(
            FakeNode(text = "숨김", isVisible = false),
            FakeNode(text = "크기 없음", bounds = Bounds(0, 0, 0, 0)),
            FakeNode(text = "화면 밖", bounds = Bounds(0, 5000, 100, 5100)),
            FakeNode(text = "보임", bounds = Bounds(0, 100, 100, 200)),
        )
        val s = ScreenReader().read(root, "p", "앱", screen = Bounds(0, 0, 1080, 2340))
        assertEquals(listOf("보임"), s.elements.map { it.label })
    }

    @Test
    fun `스위치와 선택 상태를 표시한다`() {
        val s = screenOf(
            "p", "설정",
            FakeNode(className = "android.widget.Switch", text = "Wi-Fi", isClickable = true, isCheckable = true, isChecked = true),
            FakeNode(className = "android.widget.TextView", text = "채팅", isClickable = true, isSelected = true),
            button("다음", enabled = false),
        )
        val lines = s.render().lines()
        assertEquals("[1] 스위치 \"Wi-Fi\" (켜짐)", lines[1])
        assertEquals("[2] 버튼 \"채팅\" (선택됨)", lines[2])
        assertEquals("[3] 버튼 \"다음\" (비활성)", lines[3])
    }

    @Test
    fun `이름 없는 버튼은 id로 구분한다`() {
        val s = screenOf("p", "앱", icon(id = "com.app:id/send_button"))
        assertEquals("이름 없음, id: send_button", s.elements[0].label)
    }

    @Test
    fun `요소가 너무 많으면 잘랐다고 알린다`() {
        val many = (1..50).map { label("줄 $it") }.toTypedArray()
        val s = ScreenReader(maxElements = 10).read(group(*many), "p", "앱")
        assertEquals(10, s.elements.size)
        assertTrue(s.truncated)
        assertTrue(s.render().contains("일부만 표시"))
    }

    @Test
    fun `긴 글은 줄인다`() {
        val s = screenOf("p", "앱", label("가".repeat(300)))
        assertTrue(s.elements[0].label.length <= 81)
    }

    @Test
    fun `차단된 화면과 읽을 수 없는 화면`() {
        assertTrue(ScreenSnapshot.blocked("viva.republica.toss", "토스").render().contains("화면을 읽지 않습니다"))
        assertTrue(ScreenReader().read(null, "p", "앱").render().contains("읽을 수 없습니다"))
    }
}
