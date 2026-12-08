package com.mslee.galaxyvoice.service

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.graphics.RectF
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import com.mslee.galaxyvoice.R
import com.mslee.galaxyvoice.core.safety.ConfirmRequest
import com.mslee.galaxyvoice.data.AppSettings
import com.mslee.galaxyvoice.databinding.OverlayBubbleBinding
import com.mslee.galaxyvoice.databinding.OverlayConfirmBinding
import com.mslee.galaxyvoice.databinding.OverlayStatusBinding
import kotlinx.coroutines.delay
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 다른 앱 위에 띄우는 것들: 떠 있는 마이크 버튼, 상태창, 확인창.
 * 모두 접근성 오버레이 창이라 별도의 '다른 앱 위에 표시' 권한이 필요 없다.
 * 모든 함수는 메인 스레드에서 부른다.
 */
class OverlayController(
    private val service: VoiceAccessibilityService,
    private val settings: AppSettings,
) {
    enum class BubbleState { IDLE, LISTENING, WORKING }

    /** 떠 있는 버튼을 눌렀을 때. */
    var onBubbleTap: () -> Unit = {}

    private val wm: WindowManager = service.getSystemService(WindowManager::class.java)
    private val inflater = LayoutInflater.from(ContextThemeWrapper(service, R.style.Theme_GalaxyVoice))
    private val density = service.resources.displayMetrics.density

    private var bubble: OverlayBubbleBinding? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var bubbleState = BubbleState.IDLE
    private var status: OverlayStatusBinding? = null
    private var confirm: OverlayConfirmBinding? = null
    private var awake: View? = null

    private fun dp(value: Int): Int = (value * density).roundToInt()

    private fun screenWidth(): Int = wm.maximumWindowMetrics.bounds.width()
    private fun screenHeight(): Int = wm.maximumWindowMetrics.bounds.height()
    private fun panelWidth(): Int = min(screenWidth() - dp(24), dp(440))

    // ── 떠 있는 버튼 ───────────────────────────────────────────

    @SuppressLint("ClickableViewAccessibility")
    fun showBubble() {
        if (bubble != null) return
        val binding = OverlayBubbleBinding.inflate(inflater)
        val size = dp(BUBBLE_DP)
        val params = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = settings.bubbleX.takeIf { it >= 0 } ?: (screenWidth() - size - dp(12))
            y = settings.bubbleY.takeIf { it >= 0 } ?: (screenHeight() * 0.55f).roundToInt()
        }
        clamp(params)
        binding.root.setOnClickListener { onBubbleTap() }
        binding.root.setOnTouchListener(DragListener(params))
        if (!add(binding.root, params)) return
        bubble = binding
        bubbleParams = params
        applyBubbleState()
    }

    fun hideBubble() {
        bubble?.let { remove(it.root) }
        bubble = null
        bubbleParams = null
    }

    fun setBubbleState(state: BubbleState) {
        bubbleState = state
        applyBubbleState()
    }

    private fun applyBubbleState() {
        val binding = bubble ?: return
        val (color, icon, description) = when (bubbleState) {
            BubbleState.IDLE -> Triple(R.color.brand, R.drawable.ic_mic, "갤럭시 음성 명령")
            BubbleState.LISTENING -> Triple(R.color.listening, R.drawable.ic_mic, "듣는 중. 누르면 취소")
            BubbleState.WORKING -> Triple(R.color.working, R.drawable.ic_stop, "실행 중. 누르면 정지")
        }
        binding.root.backgroundTintList = ColorStateList.valueOf(service.getColor(color))
        binding.icon.setImageResource(icon)
        binding.root.contentDescription = description
    }

    /** 화면이 돌아가면 버튼이 화면 밖에 남지 않게 다시 맞춘다. */
    fun onScreenChanged() {
        val binding = bubble
        val params = bubbleParams
        if (binding != null && params != null) {
            clamp(params)
            update(binding.root, params)
        }
        status?.let { update(it.root, (it.root.layoutParams as WindowManager.LayoutParams).apply { width = panelWidth() }) }
        confirm?.let { update(it.root, (it.root.layoutParams as WindowManager.LayoutParams).apply { width = panelWidth() }) }
    }

    private fun clamp(params: WindowManager.LayoutParams) {
        val size = dp(BUBBLE_DP)
        params.x = params.x.coerceIn(0, (screenWidth() - size).coerceAtLeast(0))
        params.y = params.y.coerceIn(0, (screenHeight() - size - dp(48)).coerceAtLeast(0))
    }

    private inner class DragListener(private val params: WindowManager.LayoutParams) : View.OnTouchListener {
        private val slop = ViewConfiguration.get(service).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var dragging = false

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(view: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!dragging && hypot(dx, dy) > slop) dragging = true
                    if (dragging) {
                        params.x = startX + dx.roundToInt()
                        params.y = startY + dy.roundToInt()
                        clamp(params)
                        update(view, params)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        settings.bubbleX = params.x
                        settings.bubbleY = params.y
                    } else {
                        view.performClick()
                    }
                }
            }
            return true
        }
    }

    /**
     * 손가락 동작을 흉내 낼 때, 그 자리에 떠 있는 버튼이 있으면 버튼이 대신 눌린다.
     * 동작이 버튼과 겹칠 때만 잠깐 터치가 버튼을 통과하게 한다.
     */
    suspend fun <T> withPassThrough(touched: RectF, block: suspend () -> T): T {
        val binding = bubble
        val params = bubbleParams
        if (binding == null || params == null || !overlaps(binding.root, touched)) return block()
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        update(binding.root, params)
        try {
            delay(PASS_THROUGH_SETTLE_MS) // 창 설정이 터치 처리에 반영될 시간
            return block()
        } finally {
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            if (bubble === binding) update(binding.root, params)
        }
    }

    private fun overlaps(view: View, touched: RectF): Boolean {
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        val margin = dp(8).toFloat()
        val area = RectF(
            location[0] - margin, location[1] - margin,
            location[0] + view.width + margin, location[1] + view.height + margin,
        )
        return area.left <= touched.right && touched.left <= area.right &&
            area.top <= touched.bottom && touched.top <= area.bottom
    }

    /** 화면 사진을 찍는 동안 이 앱의 떠 있는 창들을 잠깐 감춘다(앱 화면을 가리지 않게). */
    suspend fun <T> hiddenForCapture(block: suspend () -> T): T {
        val views = listOfNotNull(bubble?.root, status?.root, confirm?.root)
        val previous = views.map { it.visibility }
        views.forEach { it.visibility = View.INVISIBLE }
        try {
            delay(CAPTURE_SETTLE_MS) // 감춘 화면이 실제로 그려질 시간
            return block()
        } finally {
            views.forEachIndexed { i, v -> v.visibility = previous[i] }
        }
    }

    // ── 상태창 ─────────────────────────────────────────────────

    /** 화면 위쪽에 진행 상황을 보여 준다. 터치는 통과하고, 떠 있는 동안 화면이 꺼지지 않는다. */
    fun showStatus(title: String, detail: String? = null) {
        val binding = status ?: OverlayStatusBinding.inflate(inflater).also { created ->
            val params = WindowManager.LayoutParams(
                panelWidth(), WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = dp(8)
            }
            if (!add(created.root, params)) return
            status = created
        }
        binding.title.text = title
        binding.detail.text = detail.orEmpty()
        binding.detail.visibility = if (detail.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    fun hideStatus() {
        status?.let { remove(it.root) }
        status = null
    }

    /**
     * 뒤에서 도는 일(연속 재생·자동 스크롤)이 있는 동안 화면이 꺼지지 않게 한다.
     * 보이지 않는 점 하나짜리 창을 띄워 둔다. 터치는 통과한다.
     */
    fun keepAwake(on: Boolean) {
        if (!on) {
            awake?.let { remove(it) }
            awake = null
            return
        }
        if (awake != null) return
        val view = View(service)
        val params = WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.START }
        if (add(view, params)) awake = view
    }

    // ── 확인창 ─────────────────────────────────────────────────

    fun showConfirm(request: ConfirmRequest, onAnswer: (Boolean) -> Unit) {
        hideConfirm()
        val binding = OverlayConfirmBinding.inflate(inflater)
        binding.category.text = "${request.category.label} 전 확인"
        binding.title.text = request.title
        binding.detail.text = request.detail
        binding.detail.visibility = if (request.detail.isBlank()) View.GONE else View.VISIBLE
        binding.yes.setOnClickListener { onAnswer(true) }
        binding.no.setOnClickListener { onAnswer(false) }
        val params = WindowManager.LayoutParams(
            panelWidth(), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(32)
        }
        if (add(binding.root, params)) confirm = binding
    }

    fun hideConfirm() {
        confirm?.let { remove(it.root) }
        confirm = null
    }

    fun destroy() {
        keepAwake(false)
        hideConfirm()
        hideStatus()
        hideBubble()
    }

    // ── 창 다루기 ──────────────────────────────────────────────

    private fun add(view: View, params: WindowManager.LayoutParams): Boolean = try {
        wm.addView(view, params)
        true
    } catch (e: Exception) {
        false // 서비스가 막 꺼지는 중일 때
    }

    private fun update(view: View, params: WindowManager.LayoutParams) {
        try {
            wm.updateViewLayout(view, params)
        } catch (e: Exception) {
            // 창이 이미 사라진 경우
        }
    }

    private fun remove(view: View) {
        try {
            wm.removeViewImmediate(view)
        } catch (e: Exception) {
            // 창이 이미 사라진 경우
        }
    }

    private companion object {
        const val BUBBLE_DP = 56
        const val PASS_THROUGH_SETTLE_MS = 90L
        const val CAPTURE_SETTLE_MS = 120L
    }
}
