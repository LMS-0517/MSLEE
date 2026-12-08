package com.mslee.galaxyvoice

import com.mslee.galaxyvoice.core.safety.BlockedApps
import com.mslee.galaxyvoice.core.safety.Category
import com.mslee.galaxyvoice.core.safety.SafetyPolicy
import com.mslee.galaxyvoice.core.safety.Verdict
import com.mslee.galaxyvoice.core.safety.YesNo
import com.mslee.galaxyvoice.core.screen.ScreenSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyTest {
    private val policy = SafetyPolicy()

    // ---------- 차단 앱 ----------

    @Test
    fun `금융과 인증 앱은 차단한다`() {
        val b = BlockedApps()
        assertTrue(b.isBlocked("viva.republica.toss", "토스"))
        assertTrue(b.isBlocked("com.kakaobank.channel", "카카오뱅크"))
        assertTrue(b.isBlocked("com.samsung.android.spay", "Samsung Wallet"))
        assertTrue(b.isBlocked("com.example.newapp", "우리동네 은행"))
        assertTrue(b.isBlocked("com.example.newapp", "네이버페이"))
        assertTrue(b.isBlocked("kr.co.somebank.mobile", "모바일"))
        assertTrue(b.isBlocked("com.foo.appcard", "어떤 앱"))
        assertTrue(b.isBlocked("com.foo.app", "PASS"))
        assertTrue(b.isBlocked("com.foo.app", "Google Pay"))
    }

    @Test
    fun `금융과 무관한 앱은 차단하지 않는다`() {
        val b = BlockedApps()
        assertFalse(b.isBlocked("com.kakao.talk", "카카오톡"))
        assertFalse(b.isBlocked("com.kakao.page", "카카오페이지"))
        assertFalse(b.isBlocked("com.facebook.katana", "페이스북"))
        assertFalse(b.isBlocked("com.google.android.youtube", "YouTube"))
        assertFalse(b.isBlocked("com.android.settings", "설정"))
        assertFalse(b.isBlocked("com.sec.android.app.launcher", "One UI 홈"))
        assertFalse(b.isBlocked("com.google.android.apps.maps", "지도"))
        assertFalse(b.isBlocked("com.coupang.mobile", "쿠팡"))
        assertFalse(b.isBlocked("com.foo.toast", "토스트"))
        assertFalse(b.isBlocked("com.foo.passwordless", "Password Tips"))
    }

    @Test
    fun `이 앱 자신과 권한 화면은 사용자가 풀어도 차단한다`() {
        val b = BlockedApps(allowed = listOf("com.mslee.galaxyvoice", "com.google.android.permissioncontroller"))
        assertTrue(b.isBlocked("com.mslee.galaxyvoice", "갤럭시"))
        assertTrue(b.isBlocked("com.google.android.permissioncontroller", "권한 컨트롤러"))
        assertTrue(b.isBlocked("com.google.android.packageinstaller", "패키지 설치 프로그램"))
    }

    @Test
    fun `사용자가 차단을 더하거나 뺄 수 있다`() {
        val b = BlockedApps(extraBlocked = listOf("com.kakao.talk", "일기"), allowed = listOf("viva.republica.toss", "네이버페이"))
        assertTrue(b.isBlocked("com.kakao.talk", "카카오톡"))
        assertTrue(b.isBlocked("com.foo.diary", "나의 일기장"))
        assertFalse(b.isBlocked("viva.republica.toss", "토스"))
        assertFalse(b.isBlocked("com.naverfin.payapp", "네이버페이"))
    }

    // ---------- 확인 관문 ----------

    @Test
    fun `전송 버튼은 확인받고 질문에 목적과 입력 내용을 담는다`() {
        val s = screenOf("com.kakao.talk", "카카오톡", input(hint = "메시지 입력", text = "10분 늦습니다"), button(desc = "전송"))
        val v = policy.checkTap(s.element(2)!!, s, "김과장에게 '10분 늦습니다' 메시지 전송", typed = "10분 늦습니다")
        v as Verdict.Confirm
        assertEquals(Category.SEND, v.request.category)
        assertEquals("김과장에게 '10분 늦습니다' 메시지 전송. 진행할까요?", v.request.spoken)
        assertTrue(v.request.detail.contains("누를 버튼: \"전송\""))
        assertTrue(v.request.detail.contains("입력한 내용: \"10분 늦습니다\""))
        assertTrue(v.request.detail.contains("카카오톡"))
    }

    @Test
    fun `앞선 명령에서 써 둔 글도 보내기 전 확인 질문에서 읽어 준다`() {
        // 대화를 이어 가며 "…라고 써줘" 다음에 "보내줘"라고 하면, 이번 명령에서 입력한 글은 없다.
        val s = screenOf("com.kakao.talk", "카카오톡", input(hint = "메시지 입력", text = "10분 늦습니다"), button(desc = "전송"))
        val v = policy.checkTap(s.element(2)!!, s, "김과장에게 메시지 전송") as Verdict.Confirm
        assertEquals("김과장에게 메시지 전송. 내용은 \"10분 늦습니다\"입니다. 진행할까요?", v.request.spoken)
        assertTrue(v.request.detail.contains("입력한 내용: \"10분 늦습니다\""))

        val noPurpose = policy.checkTap(s.element(2)!!, s, purpose = null) as Verdict.Confirm
        assertEquals("카카오톡에서 \"10분 늦습니다\" 내용으로 전송 버튼을 누를까요?", noPurpose.request.spoken)

        // 입력칸이 여러 개면 어느 것이 보낼 내용인지 알 수 없으니 화면에만 나열한다.
        val mail = screenOf(
            "com.mail", "메일",
            input(hint = "받는 사람", text = "kim@example.com"), input(hint = "제목", text = "회의록"), button("보내기"),
        )
        val many = policy.checkTap(mail.element(3)!!, mail, "김과장에게 메일 보내기") as Verdict.Confirm
        assertEquals("김과장에게 메일 보내기. 진행할까요?", many.request.spoken)
        assertTrue(many.request.detail.contains("받는 사람: \"kim@example.com\""))
        assertTrue(many.request.detail.contains("제목: \"회의록\""))

        // 엔터로 보내는 경우에도 입력칸의 실제 내용을 읽어 준다.
        val enter = policy.checkEnter(s, fieldLabel = null, typed = null) as Verdict.Confirm
        assertEquals("카카오톡에서 \"10분 늦습니다\", 그대로 보낼까요?", enter.request.spoken)
    }

    @Test
    fun `보내기가 아닌 확인 질문에는 입력칸의 글을 읽지 않는다`() {
        val s = screenOf("p", "쇼핑", input(hint = "검색", text = "운동화"), button("결제하기"))
        val v = policy.checkTap(s.element(2)!!, s, purpose = null) as Verdict.Confirm
        assertEquals(Category.PAY, v.request.category)
        assertEquals("쇼핑에서 결제하기 버튼을 누를까요?", v.request.spoken)
        assertFalse(v.request.detail.contains("운동화"))
    }

    @Test
    fun `목적이 없으면 버튼 이름으로 묻는다`() {
        val s = screenOf("p", "쇼핑", button("결제하기"))
        val v = policy.checkTap(s.element(1)!!, s, purpose = null) as Verdict.Confirm
        assertEquals(Category.PAY, v.request.category)
        assertEquals("쇼핑에서 결제하기 버튼을 누를까요?", v.request.spoken)
    }

    @Test
    fun `종류별 민감 버튼`() {
        fun category(text: String) = SafetyPolicy.keywordCategory(text)
        assertEquals(Category.PAY, category("바로 구매"))
        assertEquals(Category.PAY, category("송금"))
        assertEquals(Category.DELETE, category("대화방 나가기"))
        assertEquals(Category.DELETE, category("모두 지우기"))
        assertEquals(Category.CALL, category("영상통화"))
        assertEquals(Category.CALL, category("전화"))
        assertEquals(Category.SEND, category("Send"))
        assertEquals(Category.POST, category("게시"))
        assertEquals(Category.GRANT, category("허용"))
        assertNull(category("검색"))
        assertNull(category("다음"))
        assertNull(category("전화번호"))
    }

    @Test
    fun `긴 목록 줄에 민감한 낱말이 섞여 있어도 묻지 않는다`() {
        val s = screenOf(
            "com.kakao.talk", "카카오톡",
            group(label("김과장"), label("내일 오전에 전화 주시면 결제 건 말씀드릴게요"), clickable = true),
        )
        assertEquals(Verdict.Allow, policy.checkTap(s.element(1)!!, s, "김과장 대화방 열기"))
    }

    @Test
    fun `이름 없는 아이콘 버튼은 id로 판단한다`() {
        val s = screenOf("p", "메신저", icon(id = "com.app:id/btnSend"), icon(id = "com.app:id/emoji_button"))
        assertTrue(policy.checkTap(s.element(1)!!, s, null) is Verdict.Confirm)
        assertEquals(Verdict.Allow, policy.checkTap(s.element(2)!!, s, null))
    }

    @Test
    fun `삭제 대화상자의 확인 버튼은 확인받는다`() {
        val dialog = screenOf("p", "갤러리", label("사진 3장을 삭제하시겠습니까?"), button("취소"), button("확인"))
        val v = policy.checkTap(dialog.element(3)!!, dialog, null) as Verdict.Confirm
        assertEquals(Category.DELETE, v.request.category)
        assertEquals(Verdict.Allow, policy.checkTap(dialog.element(2)!!, dialog, null))

        val harmless = screenOf("p", "앱", label("업데이트 내용을 확인했습니다"), button("확인"))
        assertEquals(Verdict.Allow, policy.checkTap(harmless.element(2)!!, harmless, null))
    }

    @Test
    fun `비밀번호 칸과 차단 화면은 거부한다`() {
        val s = screenOf("p", "로그인", password(), label("안내"))
        assertTrue(policy.checkTap(s.element(1)!!, s, null) is Verdict.Deny)
        assertTrue(policy.checkType(s.element(1)!!, s) is Verdict.Deny)
        assertTrue(policy.checkType(s.element(2)!!, s) is Verdict.Deny)

        val normal = screenOf("p", "앱", input(hint = "이름"))
        assertEquals(Verdict.Allow, policy.checkType(normal.element(1)!!, normal))
        val blocked = ScreenSnapshot.blocked("viva.republica.toss", "토스")
        assertTrue(policy.checkTap(normal.element(1)!!, blocked, null) is Verdict.Deny)
        assertTrue(policy.checkEnter(blocked, "검색", "x") is Verdict.Deny)
    }

    @Test
    fun `엔터는 검색창이면 그냥 누르고 그 밖에는 확인받는다`() {
        val s = screenOf("p", "메신저", input(hint = "메시지 입력"))
        assertEquals(Verdict.Allow, policy.checkEnter(s, "검색어를 입력하세요", "날씨"))
        assertEquals(Verdict.Allow, policy.checkEnter(s, "query_text", "날씨"))
        val v = policy.checkEnter(s, "메시지 입력", "안녕하세요") as Verdict.Confirm
        assertTrue(v.request.spoken.contains("안녕하세요"))
        assertTrue(policy.checkEnter(s, null, null) is Verdict.Confirm)
    }

    // ---------- 예/아니오 ----------

    @Test
    fun `확인 질문의 답을 해석한다`() {
        val yes = listOf(
            "응", "네", "예", "어 보내", "그래", "보내줘", "진행해", "좋아요", "네 맞아요", "오케이", "해", "yes",
            "네네", "응 응", "네, 보내주세요.", "응 그렇게 해줘", "어 그래 보내", "보내도 돼", "네 진행해 주세요",
            "그래 바로 보내", "확인", "네 부탁드립니다", "보내면 돼", "삭제해", "응 지워줘", "결제해 주세요", "OK", "go ahead",
        )
        for (answer in yes) assertEquals(answer, true, YesNo.parse(answer))

        val no = listOf(
            "아니", "아니요", "보내지 마", "취소", "하지마", "안 보내", "그만", "됐어", "no", "아니 보내지마",
            "안 돼", "안돼요", "보내지 말아줘", "아직", "잠깐만", "나중에 할게", "싫어", "노", "멈춰",
        )
        for (answer in no) assertEquals(answer, false, YesNo.parse(answer))

        for (unknown in listOf("", "   ", "어디로 가는데", "음", "...", null)) {
            assertNull(unknown, YesNo.parse(unknown))
        }
    }

    @Test
    fun `승낙의 낱말이 섞여 있을 뿐인 답은 승인으로 보지 않는다`() {
        // 예전에는 '보내'·'확인' 같은 낱말이 들어 있거나 첫 낱말이 '어'이기만 하면 승인으로 처리했다.
        val notApproval = listOf(
            "보내면 안 되는데", "그거 보내면 안 될 것 같아", "보내지 않을래", "진행하지 않겠습니다", "아직 확인 못 했어",
            "누구한테 보내는 거야", "보내기 전에 다시 읽어줘", "어 잠깐만", "보내는 사람이 누구야", "확인해 보고 말해줄게",
            "뭐라고 보내는데", "해도 되나", "어 그게 뭐였더라", "네 근데 내용을 바꿔줘", "보내긴 보내는데 내일 보내",
            "진행 상황 알려줘", "실행하면 어떻게 돼", "눌러도 괜찮을까", "어제 보낸 거 말이야", "네이버 열어줘",
        )
        for (answer in notApproval) assertTrue(answer, YesNo.parse(answer) != true)

        // 아주 긴 답은 승낙의 말만 되풀이해도 승인하지 않고, 판정도 금방 끝난다.
        assertNull(YesNo.parse("네".repeat(200)))
        assertNull(YesNo.parse("응 ".repeat(100) + "뭐"))
    }
}
