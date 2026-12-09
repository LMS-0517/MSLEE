package com.mslee.galaxyvoice.voice

import android.app.Activity
import android.os.Bundle
import com.mslee.galaxyvoice.data.AppSettings
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 서비스가 듣기 화면에 일을 맡기고 결과를 돌려받는 창구. */
object ListenBroker {
    class Request(val options: SpeechInput.Options) {
        val resumed = CompletableDeferred<Unit>()
        val result = CompletableDeferred<SpeechInput.Result>()
    }

    @Volatile private var pending: Request? = null
    @Volatile private var active: ListenActivity? = null

    fun post(request: Request) {
        pending = request
    }

    fun take(): Request? = pending.also { pending = null }

    fun attach(activity: ListenActivity) {
        active = activity
    }

    fun detach(activity: ListenActivity) {
        if (active === activity) active = null
    }

    /** 듣기를 그만두고 화면을 닫는다. 화면이 완전히 닫히기를 기다리지 않고 마이크부터 끊는다. */
    fun cancel() {
        pending = null
        active?.abort()
    }
}

/**
 * 투명한 듣기 화면. 다른 앱이 앞에 있을 때 서비스에서 마이크를 바로 열 수 없는 폰에서만 쓴다.
 * 이 화면이 잠깐 앞에 있는 동안 음성을 듣고, 끝나면 바로 닫혀 원래 앱으로 돌아간다.
 */
class ListenActivity : Activity() {
    private var request: ListenBroker.Request? = null
    private var job: Job? = null
    private var started = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        request = ListenBroker.take()
        if (request == null) {
            finish()
            return
        }
        ListenBroker.attach(this)
    }

    override fun onResume() {
        super.onResume()
        val req = request ?: return
        if (started) return
        started = true
        req.resumed.complete(Unit)
        // 듣다가 난 오류가 앱 전체(접근성 서비스)를 끄지 않게 받아서, 실패로 돌려주고 화면을 닫는다.
        val guard = CoroutineExceptionHandler { _, e ->
            req.result.complete(SpeechInput.Result.Failed(SpeechInput.Reason.ERROR, via = "듣기 화면 오류: ${e.javaClass.simpleName}"))
            close()
        }
        job = CoroutineScope(Dispatchers.Main.immediate + guard).launch {
            delay(120) // 화면이 완전히 앞에 온 뒤에 마이크를 연다
            val result = SpeechInput(this@ListenActivity, AppSettings(this@ListenActivity)).listen(req.options)
            req.result.complete(result)
            close()
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isFinishing) close() // 다른 화면에 가려지면 듣기를 끝낸다
    }

    override fun onDestroy() {
        job?.cancel()
        request?.result?.complete(SpeechInput.Result.Failed(SpeechInput.Reason.ERROR, via = "듣기 화면이 닫힘"))
        request?.resumed?.complete(Unit)
        ListenBroker.detach(this)
        super.onDestroy()
    }

    /** 서비스 쪽에서 듣기를 그만둘 때. */
    fun abort() {
        job?.cancel()
        close()
    }

    private fun close() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
