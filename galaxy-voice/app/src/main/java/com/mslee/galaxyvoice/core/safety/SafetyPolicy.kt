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

    /**
     * 사진 좌표로 직접 터치하기 전의 검사. [hit]은 그 자리를 덮는 가장 작은 화면 요소(없으면 null).
     * 요소가 있으면 tap과 같은 기준을 쓰고, 이어서 Claude가 적은 목적 문장에 보내기·결제·삭제 같은 말이
     * 있으면 확인받는다. 문장이라 엉뚱하게 걸릴 수 있지만, 확인을 더 받는 쪽으로만 틀린다.
     */
    fun checkPoint(hit: Element?, screen: ScreenSnapshot, purpose: String?): Verdict {
        if (screen.blocked) return Verdict.Deny(BLOCKED_SCREEN)
        if (hit != null) {
            val verdict = checkTap(hit, screen, purpose)
            if (verdict != Verdict.Allow) return verdict
        }
        val category = purpose?.let { keywordCategory(it) } ?: return Verdict.Allow
        return Verdict.Confirm(buildRequest(category, hit?.label.orEmpty(), screen, purpose, null))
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
        val content = typed?.takeIf { it.isNotBlank() } ?: filledInputs(screen).singleOrNull()?.value
        val shown = content?.let { "\"${it.take(60)}\"" } ?: "입력칸의 내용"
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
        val sending = category == Category.SEND || category == Category.POST
        // 이번 명령에서 입력한 글이 없으면(대화를 이어 가며 앞선 명령에서 써 둔 경우) 화면의 입력칸에 실제로 들어 있는 글을 보여 준다.
        val filled = if (typed.isNullOrBlank() && sending) filledInputs(screen) else emptyList()
        val content = typed?.takeIf { it.isNotBlank() } ?: filled.singleOrNull()?.value
        val detail = buildString {
            append("앱: ").append(screen.appLabel).append('\n')
            append("누를 버튼: \"").append(button.take(40)).append("\"")
            if (content != null) {
                append("\n입력한 내용: \"").append(content.take(120)).append('"')
            } else {
                for (field in filled.take(3)) {
                    append('\n').append(field.label.take(20).ifEmpty { "입력칸" }).append(": \"")
                    append(field.value.orEmpty().take(60)).append('"')
                }
            }
        }
        val title = what ?: "\"${button.take(20)}\" 버튼을 누를까요?"
        // 말로 승인할 때는 화면을 보지 않을 수 있다. 보낼 내용이 질문에 빠져 있으면 함께 읽어 준다.
        val unsaid = content?.trim()?.takeIf { sending && it.isNotEmpty() && (what == null || !what.contains(it)) }?.take(SPOKEN_CONTENT)
        val spoken = when {
            what != null && unsaid != null -> "$what. 내용은 \"$unsaid\"입니다. 진행할까요?"
            what != null -> "$what. 진행할까요?"
            unsaid != null -> "${screen.appLabel}에서 \"$unsaid\" 내용으로 ${button.take(20)} 버튼을 누를까요?"
            else -> "${screen.appLabel}에서 ${button.take(20)} 버튼을 누를까요?"
        }
        return ConfirmRequest(category, title, detail, spoken)
    }

    /** 화면의 입력칸 가운데 글이 들어 있는 것(비밀번호 칸 제외). */
    private fun filledInputs(screen: ScreenSnapshot): List<Element> =
        screen.elements.filter { it.role == Role.INPUT && !it.masked && !it.value.isNullOrBlank() }

    companion object {
        const val BLOCKED_SCREEN =
            "이 앱은 금융·인증 등 차단 목록에 있어 화면을 읽거나 조작할 수 없습니다. " +
                "다른 앱이 필요하면 open_app을 쓰고, 이 앱에서 해야 하는 일이면 사용자에게 안전을 위해 조작하지 않는다고 알려 주세요."
        const val PASSWORD_FIELD = "비밀번호 칸은 가려져 있으며 누르거나 입력할 수 없습니다. 사용자가 직접 입력하도록 안내하세요."

        private const val SHORT_LABEL = 20

        /** 확인 질문에서 소리 내어 읽어 주는 내용의 최대 길이. */
        private const val SPOKEN_CONTENT = 80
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

/**
 * 확인 질문에 대한 음성 답을 예/아니오로 해석한다. 알 수 없으면 null(다시 묻거나 화면 버튼을 기다린다).
 *
 * 되돌릴 수 없는 동작의 마지막 관문이므로 '예'는 좁게 잡는다. 답 전체가 짧은 승낙의 말일 때만 예로 보고,
 * "보내면 안 되는데"나 "누구한테 보내는 거야"처럼 승낙의 낱말이 섞여 있을 뿐인 문장은 예로 보지 않는다.
 */
object YesNo {
    /** 하나라도 들어 있으면 거절로 본다. 망설임("잠깐", "아직")도 하지 않는 쪽으로 처리한다. */
    private val NO = Regex(
        "아니|아냐|않|못|(?<![가-힣])안\\s?[가-힣]|지\\s?(마|말)|말고|말아|취소|그만|멈춰|멈추|중지|스톱|보류|" +
            "싫|됐어|됐습니다|노노|잠깐|잠시|기다려|아직|나중|다음에|\\b(no|nope|not|don't|dont|cancel|stop|wait)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val NO_WHOLE = setOf("노", "놉", "안", "ㄴㄴ")

    private const val AGREE =
        "응|엉|웅|어|네|예|넵|넹|그래|그래요|그럼|그럼요|맞아|맞아요|맞습니다|" +
            "좋아|좋아요|좋습니다|오케이|오키|ㅇㅇ|콜|물론|물론이지|당연하지|알겠어|알았어|ok|okay|yes|yeah|yep|sure"
    private const val HOW = "그렇게|그대로|바로|지금|얼른|빨리|어서|그냥"
    private const val VERB = "보내|전송해|진행해|진행시켜|실행해|눌러|결제해|구매해|주문해|삭제해|지워|걸어|전화해|올려|게시해|해|확인해"
    private const val ACT =
        "(?:$VERB)(?:줘|줘요|주세요|요|라|도돼|도돼요|도됩니다|도좋아|도좋아요|면돼|면돼요|면됩니다)?|" +
            "전송|진행|실행|확인|보내기|전송하기|실행하기|하세요|부탁해|부탁해요|부탁합니다|부탁드립니다|send|sendit|goahead|doit|please|yesplease"

    /** 띄어쓰기와 문장부호를 뺀 답 전체가 [승낙의 말]* [어떻게]? [하라는 말]? [승낙의 말]* 꼴일 때만 예. */
    private val YES = Regex("^(?:$AGREE)*(?:(?:$HOW)?(?:$ACT))?(?:$AGREE)*$", RegexOption.IGNORE_CASE)
    private val SKIP = Regex("[\\s,.!?~…·]+")

    /** 승낙의 말은 짧다. 이보다 긴 답은 예로 보지 않는다. */
    private const val MAX_YES_LENGTH = 24

    /** 거절·망설임의 말이 들어 있는지. 메아리 거르기에서 이런 말은 절대 떼어 내지 않는다. */
    fun hasRefusal(text: String): Boolean {
        val s = text.trim().lowercase()
        return s.replace(SKIP, "") in NO_WHOLE || NO.containsMatchIn(s)
    }

    fun parse(answer: String?): Boolean? {
        val s = answer?.trim()?.lowercase().orEmpty()
        if (s.isEmpty()) return null
        val tight = s.replace(SKIP, "")
        if (tight.isEmpty()) return null
        if (tight.length > MAX_YES_LENGTH) return if (NO.containsMatchIn(s)) false else null
        if (tight in NO_WHOLE || NO.containsMatchIn(s)) return false
        return if (YES.matches(tight)) true else null
    }
}
