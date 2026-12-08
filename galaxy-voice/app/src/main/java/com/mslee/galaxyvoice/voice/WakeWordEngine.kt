package com.mslee.galaxyvoice.voice

/**
 * (2단계 자리) "갤럭시" 호출어를 폰 안에서 상시 듣는 엔진.
 * 1단계에는 구현이 없고, 2단계에서 sherpa-onnx 키워드 인식(1순위)이나 Vosk 한국어 인식(대안)을
 * 이 인터페이스에 맞춰 끼운다. 호출어가 들리면 VoiceController.startVoice()를 부르면 된다.
 */
interface WakeWordEngine {
    val name: String

    /** 듣기를 시작한다. 호출어가 들리면 [onWake]에 0~1 사이의 확신 정도를 넘긴다. 시작하지 못하면 false. */
    fun start(onWake: (score: Float) -> Unit): Boolean

    fun stop()

    companion object {
        const val WAKE_WORD = "갤럭시"
    }
}
