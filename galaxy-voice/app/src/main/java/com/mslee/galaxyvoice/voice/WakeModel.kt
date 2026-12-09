package com.mslee.galaxyvoice.voice

import android.content.Context
import android.util.Log
import com.mslee.galaxyvoice.data.ModelStore
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.IOException

/**
 * 호출어용 인식 모델의 상태(없음·받는 중·준비됨). 내려받기는 설정 화면을 닫아도 앱이 살아 있는 동안 이어진다.
 */
object WakeModel {
    sealed interface State {
        data object Missing : State
        data class Downloading(val percent: Int) : State
        data class Failed(val message: String) : State
        data object Deleting : State
        data object Ready : State
    }

    // 예상하지 못한 오류가 접근성 서비스(앱 전체)를 끄지 않게 마지막에 받아 둔다.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            CoroutineExceptionHandler { _, e -> android.util.Log.e("GalaxyWake", "처리하지 못한 오류", e) },
    )
    private val mutable = MutableStateFlow<State>(State.Missing)
    private var job: Job? = null

    @Volatile
    private var cancel = false

    val state: StateFlow<State> get() = mutable

    /** 저장된 파일을 보고 상태를 맞춘다(받는 중이면 건드리지 않는다). */
    fun check(context: Context): State {
        if (job?.isActive != true && mutable.value !is State.Failed) {
            mutable.value = if (WakeListener.modelStore(context).ready) State.Ready else State.Missing
        }
        return mutable.value
    }

    fun download(context: Context) {
        if (job?.isActive == true) return
        val store = WakeListener.modelStore(context)
        cancel = false
        mutable.value = State.Downloading(0)
        job = scope.launch {
            try {
                var shown = -1
                store.download(
                    onProgress = { done, total ->
                        val percent = (done * 100 / total.coerceAtLeast(1)).toInt()
                        if (percent != shown) {
                            shown = percent
                            mutable.value = State.Downloading(percent)
                        }
                    },
                    cancelled = { cancel },
                )
                mutable.value = State.Ready
            } catch (e: IOException) {
                Log.w("GalaxyWake", "모델 내려받기 실패", e)
                mutable.value = if (cancel) State.Missing else State.Failed(e.message ?: "내려받지 못했습니다.")
            } catch (e: Exception) {
                Log.e("GalaxyWake", "모델 내려받기 오류", e)
                mutable.value = State.Failed("${e.javaClass.simpleName}: ${e.message.orEmpty()}")
            }
        }
    }

    fun cancel() {
        cancel = true
    }

    /** 모델 파일을 지운다. 듣기는 부른 쪽에서 먼저 멈춰 둔다. */
    fun delete(context: Context) {
        if (mutable.value != State.Ready) return
        val previous = job
        val store = WakeListener.modelStore(context)
        // 준비 안 됨으로 먼저 알려 호출어 듣기가 멈추게 한다. 엔진은 듣기가 멈춘 뒤에야 내려놓을 수 있다.
        store.invalidate()
        mutable.value = State.Deleting
        job = scope.launch {
            previous?.join()
            WakeListener.dropEngine()
            store.delete()
            mutable.value = State.Missing
        }
    }
}
