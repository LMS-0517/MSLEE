package com.mslee.galaxyvoice.core.agent

import com.mslee.galaxyvoice.core.safety.ConfirmRequest

/** 명령을 처리하는 동안 사용자와 주고받는 창구(화면 위 상태창, 확인 질문, 되묻기). */
interface UserChannel {
    /** 진행 상황을 화면 위 상태창에 보여 준다. */
    fun status(text: String)

    /** 되돌리기 어려운 동작 직전에 확인받는다. 승인하면 true, 거절하거나 답이 없으면 false. */
    suspend fun confirm(request: ConfirmRequest): Boolean

    /** 소리 내어 묻고 답을 듣는다. 답이 없으면 null. */
    suspend fun ask(question: String): String?
}
