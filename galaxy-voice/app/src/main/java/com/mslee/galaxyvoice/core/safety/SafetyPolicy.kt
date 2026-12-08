package com.mslee.galaxyvoice.core.safety

import com.mslee.galaxyvoice.core.screen.Element
import com.mslee.galaxyvoice.core.screen.Role
import com.mslee.galaxyvoice.core.screen.ScreenSnapshot

/** 되돌리기 어려운 동작의 종류. */
enum class Category(val label: String) {
    SEND("보내기"),
    PAY("결제·송금"),
    DELETE("삭제"),
    CALL("통화"),
    POST("게시·공유"),
    GRANT("허용·설치·가입"),
}

/** 사용자에게 보여 주고 읽어 줄 확인 질문. */
data class ConfirmRequest(
    val category: Category,
    /** 화면에 크게 보이는 한 줄. */
    val title: String,
    /** 화면에 보이는 자세한 내용(여러 줄). */
    val detail: String,
    /** 소리 내어 읽을 문장. */
    val spoken: String,
)

sealed interface Verdict {
    data object Allow : Verdict
    data class Confirm(val request: ConfirmRequest) : Verdict
    data class Deny(val message: String) : Verdict
}

/**
 * 동작을 실행하기 전에 거치는 검사. AI의 판단과 상관없이 코드로 강제한다.
 * - 차단 앱 화면: 조작 불가
 * - 비밀번호 칸: 입력 불가
 * - 보내기·결제·삭제·통화·게시·허용 계열 버튼: 실행 직전에 사용자 확인
 */
class SafetyPolicy(val blockedApps: BlockedApps = BlockedApps()) {

    fun checkTap(element: Element, screen: ScreenSnapshot, purpose: String?, typed: String? = null): Verdict {
        if (screen.blocked) return Verdict.Deny(BLOCKED_SCREEN)
        if (element.masked) return Verdict.Deny(PASSWORD_FIELD)
        val category = categoryOf(element, screen) ?: return Verdict.Allow
        return Verdict.Confirm(buildRequest(category, element.label, screen, purpose, typed))
    }

    fun checkType(element: Element, screen: ScreenSnapshot): Verdict = when {
        screen.blocked -> Verdict.Deny(BLOCKED_SCREEN)
        element.masked -> Verdict.Deny(PASSWORD_FIELD)
        !element.editable -> Verdict.Deny("[${element.id}]은 입력칸이 아닙니다. 입력칸 번호를 쓰세요.")
        else -> Verdict.Allow
    }

    /**
     * 엔터 키. 검색창이면 그냥 누르고, 그 밖의 칸(메신저 입력칸 등)은 그대로 전송될 수 있어 확인받는다.
     * @param fieldLabel 이번 명령에서 마지막으로 입력한 칸의 이름. 입력한 적이 없으면 null.
     */
    fun checkEnter(screen: ScreenSnapshot, fieldLabel: String?, typed: String?): Verdict {
        if (screen.blocked) return Verdict.Deny(BLOCKED_SCREEN)
        if (fieldLabel != null && SEARCH_FIELD.containsMatchIn(fieldLabel)) return Verdict.Allow
        val shown = typed?.let { "\"${it.take(60)}\"" } ?: "입력칸의 내용"
        return Verdict.Confirm(
            ConfirmRequest(
                category = Category.SEND,
                title = "입력한 내용을 보낼까요?",
                detail = buildString {
                    append("앱: ").append(screen.appLabel).append('\n')
                    append("엔터를 누르면 ").append(shown).append("이(가) 그대로 전송될 수 있습니다.")
                },
                spoken = "${screen.appLabel}에서 $shown, 그대로 보낼까요?",
            ),
        )
    }

    /** 이 요소를 누르는 것이 되돌리기 어려운 동작인지 판단한다. 아니면 null. */
    fun categoryOf(element: Element, screen: ScreenSnapshot): Category? {
        val label = element.label
        val shortEnough = label.length <= SHORT_LABEL || (element.role == Role.BUTTON && label.length <= BUTTON_LABEL)
        if (label.isNotEmpty() && shortEnough) {
            keywordCategory(label)?.let { return it }
        }
        // 이름 없는 아이콘 버튼은 리소스 id로 판단한다(예: 메신저의 종이비행기 모양 전송 버튼).
        if (label.isEmpty() || label.startsWith("이름 없음")) {
            idCategory(element.node.viewId)?.let { return it }
        }
        // "삭제하시겠습니까? [취소] [확인]" 같은 대화상자의 확인 버튼.
        if (GENERIC_YES.matches(label.trim()) && screen.elements.size <= DIALOG_MAX_ELEMENTS) {
            for (other in screen.elements) {
                if (other.id == element.id) continue
                keywordCategory(other.label)?.let { return it }
            }
        }
        return null
    }

    private fun buildRequest(
        category: Category,
        label: String,
        screen: ScreenSnapshot,
        purpose: String?,
        typed: String?,
    ): ConfirmRequest {
        val what = purpose?.trim()?.takeIf { it.isNotEmpty() }
        val button = label.ifEmpty { "이름 없는 버튼" }
        val detail = buildString {
            append("앱: ").append(screen.appLabel).append('\n')
            append("누를 버튼: \"").append(button.take(40)).append("\"")
            if (!typed.isNullOrBlank()) append("\n입력한 내용: \"").append(typed.take(120)).append('"')
        }
        val title = what ?: "\"${button.take(20)}\" 버튼을 누를까요?"
        val spoken = if (what != null) "$what. 진행할까요?" else "${screen.appLabel}에서 ${button.take(20)} 버튼을 누를까요?"
        return ConfirmRequest(category, title, detail, spoken)
    }

    companion object {
        const val BLOCKED_SCREEN =
            "이 앱은 금융·인증 등 차단 목록에 있어 화면을 읽거나 조작할 수 없습니다. " +
                "다른 앱이 필요하면 open_app을 쓰고, 이 앱에서 해야 하는 일이면 사용자에게 안전을 위해 조작하지 않는다고 알려 주세요."
        const val PASSWORD_FIELD = "비밀번호 칸은 가려져 있으며 누르거나 입력할 수 없습니다. 사용자가 직접 입력하도록 안내하세요."

        private const val SHORT_LABEL = 20
        private const val BUTTON_LABEL = 40
        private const val DIALOG_MAX_ELEMENTS = 15

        private val GENERIC_YES = Regex("확인|예|네|계속|진행|OK|Ok|ok|Yes|YES|yes|Continue")
        private val SEARCH_FIELD = Regex("검색|search|찾기|찾아|주소|url|query|키워드", RegexOption.IGNORE_CASE)

        private val KEYWORDS: List<Pair<Category, Regex>> = listOf(
            Category.PAY to Regex(
                "결제|구매|주문|구입|송금|이체|충전|납부|후원|선물하기|\\b(pay|buy|purchase|order|checkout|donate)\\b",
                RegexOption.IGNORE_CASE,
            ),
            Category.DELETE to Regex(
                "삭제|지우|제거|초기화|탈퇴|해지|비우기|나가기|\\b(delete|remove|erase|reset|uninstall|clear all)\\b",
                RegexOption.IGNORE_CASE,
            ),
            Category.CALL to Regex(
                "통화|^전화$|전화\\s*걸|전화하기|보이스톡|페이스톡|\\b(call|dial)\\b",
                RegexOption.IGNORE_CASE,
            ),
            Category.SEND to Regex(
                "보내|전송|발송|답장|제출|\\b(send|reply|submit)\\b",
                RegexOption.IGNORE_CASE,
            ),
            Category.POST to Regex(
                "게시|올리기|업로드|트윗|\\b(post|publish|upload|tweet)\\b",
                RegexOption.IGNORE_CASE,
            ),
            Category.GRANT to Regex(
                "허용|동의|설치|수락|가입|구독|로그아웃|\\b(allow|accept|agree|install|subscribe|sign out|log out)\\b",
                RegexOption.IGNORE_CASE,
            ),
        )

        private val ID_TOKENS: Map<String, Category> = mapOf(
            "send" to Category.SEND, "submit" to Category.SEND, "reply" to Category.SEND,
            "pay" to Category.PAY, "payment" to Category.PAY, "purchase" to Category.PAY,
            "buy" to Category.PAY, "checkout" to Category.PAY,
            "delete" to Category.DELETE, "remove" to Category.DELETE, "trash" to Category.DELETE,
            "call" to Category.CALL, "dial" to Category.CALL,
            "post" to Category.POST, "publish" to Category.POST, "upload" to Category.POST,
        )
        private val CAMEL = Regex("(?<=[a-z0-9])(?=[A-Z])")

        fun keywordCategory(text: String): Category? =
            KEYWORDS.firstOrNull { it.second.containsMatchIn(text) }?.first

        fun idCategory(viewId: String?): Category? {
            val name = viewId?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: return null
            val tokens = name.replace(CAMEL, "_").lowercase().split('_', '-')
            return tokens.firstNotNullOfOrNull { ID_TOKENS[it] }
        }
    }
}

/** 확인 질문에 대한 한국어 음성 답을 예/아니오로 해석한다. 알 수 없으면 null. */
object YesNo {
    private val NO = Regex(
        "아니|아냐|안\\s?(돼|해|할|보내|눌러|됩)|지\\s?마|취소|그만|멈춰|말고|말아|싫|됐어|노노|\\b(no|nope|cancel|stop)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val YES_FIRST_WORD = setOf(
        "응", "응응", "어", "어어", "네", "네네", "예", "예예", "넵", "넹", "그래", "그래요", "맞아", "맞아요",
        "좋아", "좋아요", "오케이", "오키", "ㅇㅇ", "해", "해요", "콜", "ok", "okay", "yes", "yeah", "sure",
    )
    private val YES = Regex("보내|진행|실행|해\\s?줘|해\\s?주세요|하세요|눌러|확인|맞습니다|그렇게|부탁")
    private val TRIM = Regex("[\\s,.!?~]+")

    fun parse(answer: String?): Boolean? {
        val s = answer?.trim().orEmpty()
        if (s.isEmpty()) return null
        if (NO.containsMatchIn(s)) return false
        val first = s.split(TRIM).firstOrNull { it.isNotEmpty() }?.lowercase()
        if (first in YES_FIRST_WORD || YES.containsMatchIn(s)) return true
        return null
    }
}
