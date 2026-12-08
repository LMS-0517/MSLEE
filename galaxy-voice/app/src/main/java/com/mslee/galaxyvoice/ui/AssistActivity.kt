package com.mslee.galaxyvoice.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.mslee.galaxyvoice.service.VoiceAccessibilityService

/**
 * 홈 버튼 길게 누르기(또는 모서리 쓸어 올리기)로 불렸을 때: 화면 없이 듣기만 시작하고 바로 닫힌다.
 * 폰의 '기본 디지털 어시스턴트 앱'을 갤럭시로 바꿔 두었을 때만 쓰인다.
 */
class AssistActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val service = VoiceAccessibilityService.instance
        if (service != null) {
            service.controller.toggle()
        } else {
            startActivity(Intent(this, SetupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        finish()
    }
}
