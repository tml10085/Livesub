package app.livesub

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 浮在所有 App 上方的字幕条：
 * - 拖动字幕条任意位置可以移动；
 * - 拖动右下角的 ◢ 可以调整宽度和高度；
 * - 大小和位置按屏幕分别保存（竖屏、横屏、折叠屏内外屏各记各的），下次沿用。
 *   没调过高度时，高度随文字自动变化。
 * 屏幕大小或密度变了（旋转、折叠、展开）时，CaptureService 会重新建一个字幕条。
 */
class SubtitleOverlay(
    private val context: Context,
    private val prefs: Prefs,
    private val onClose: () -> Unit,
) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val dp = context.resources.displayMetrics.density

    /** 窗口根视图：内容 + 右下角的调整手柄叠在一起。 */
    private val frame = FrameLayout(context)
    private val content = LinearLayout(context)
    private val handle = TextView(context)
    private val status = TextView(context)
    private val original = TextView(context)
    private val translation = TextView(context)
    /** “正在说”的原文（混合模式）：在最下面单独一行，没有内容时不占位置。 */
    private val live = TextView(context)
    /** “正在说”那半句的临时译文，紧跟在它下面。 */
    private val liveTranslation = TextView(context)
    private var shown = false
    private var closeButton: View? = null
    /** 几秒没碰字幕条后，把状态行和按钮变淡。要在 init 之前声明，init 里会用到。 */
    private val dim = Runnable { setControlsAlpha(DIM_ALPHA) }

    /** 译文颜色，以及上一句用的暗一点的同色。 */
    private val textColor = prefs.textColor
    private val previousColor = (textColor and 0x00FFFFFF) or (0xA6 shl 24)

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    )

    init {
        val textSizeSp = prefs.textSizeSp
        val pad = (12 * dp).toInt()
        // 背景越透明，文字阴影越重，保证在亮色画面上也看得清
        val transparent = prefs.backgroundAlpha < 0x80
        val shadowRadius = if (transparent) 6f else 4f
        frame.background = barBackground(prefs.backgroundAlpha, dp)
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(pad, pad / 3, pad / 2, pad)
        frame.addView(
            content,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        status.setTextColor(0xFFB4BAC4.toInt())
        status.textSize = 11f
        status.setSingleLine(true)
        if (transparent) status.setShadowLayer(4f, 0f, 1f, Color.BLACK)
        topRow.addView(
            status,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        // 关闭按钮：触摸区域 40dp，方便点中
        val close = TextView(context).apply {
            text = "✕"
            setTextColor(0xCCFFFFFF.toInt())
            textSize = 16f
            if (transparent) setShadowLayer(4f, 0f, 1f, Color.BLACK)
            gravity = Gravity.CENTER
            minWidth = (40 * dp).toInt()
            minHeight = (32 * dp).toInt()
            setOnClickListener { onClose() }
        }
        closeButton = close
        topRow.addView(close)
        content.addView(topRow)

        val textEnd = pad / 2
        original.setTextColor(0xFFB8C4D0.toInt())
        original.textSize = textSizeSp * 0.68f
        if (transparent) original.setShadowLayer(shadowRadius, 0f, 1f, Color.BLACK)
        // 原文最多两行，超长时去掉前面、保留最新说的部分（见 setTail），把位置留给中文
        original.maxLines = SIDE_MAX_LINES
        original.setPadding(0, 0, textEnd, (2 * dp).toInt())
        original.visibility = if (prefs.showOriginal) View.VISIBLE else View.GONE
        content.addView(original)

        translation.setTextColor(textColor)
        translation.textSize = textSizeSp
        translation.typeface = Typeface.DEFAULT_BOLD
        translation.setLineSpacing(0f, 1.15f)
        translation.setShadowLayer(shadowRadius, 0f, 1f, Color.BLACK)
        // 右边多留一点，避免文字被右下角手柄挡住
        translation.setPadding(0, 0, (20 * dp).toInt(), 0)
        translation.isVerticalScrollBarEnabled = false
        // 文字贴顶：紧跟在原文下面，字幕条比文字高时空白留在下方；装不下时由 scrollToEnd 滚到最后几行
        translation.gravity = Gravity.TOP or Gravity.START
        translation.text = tr(R.string.waiting_speech)
        // 占满剩余高度：手动调过高度后，字幕区跟着变大变小
        content.addView(translation, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        live.setTextColor(0xFF8FD3FF.toInt())
        live.textSize = textSizeSp * 0.68f
        if (transparent) live.setShadowLayer(shadowRadius, 0f, 1f, Color.BLACK)
        live.maxLines = SIDE_MAX_LINES
        live.setPadding(0, (3 * dp).toInt(), (20 * dp).toInt(), 0)
        live.visibility = View.GONE
        content.addView(live)

        liveTranslation.setTextColor(0xFF8FD3FF.toInt())
        liveTranslation.textSize = textSizeSp * 0.82f
        liveTranslation.setShadowLayer(shadowRadius, 0f, 1f, Color.BLACK)
        liveTranslation.maxLines = SIDE_MAX_LINES
        liveTranslation.setPadding(0, 0, (20 * dp).toInt(), 0)
        liveTranslation.visibility = View.GONE
        content.addView(liveTranslation)

        // 右下角的调整大小手柄
        handle.text = "◢"
        handle.setTextColor(0x99FFFFFF.toInt())
        handle.textSize = 14f
        if (transparent) handle.setShadowLayer(4f, 0f, 1f, Color.BLACK)
        handle.gravity = Gravity.BOTTOM or Gravity.END
        handle.setPadding(0, 0, (6 * dp).toInt(), (4 * dp).toInt())
        frame.addView(
            handle,
            FrameLayout.LayoutParams((36 * dp).toInt(), (36 * dp).toInt(), Gravity.BOTTOM or Gravity.END)
        )

        params.gravity = Gravity.TOP or Gravity.START
        wake()
        setupMove()
        setupResize()
    }

    /** 拖动字幕条移动位置（上下左右）。 */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupMove() {
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        frame.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    wake()
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = clampX(startX + (event.rawX - touchX).toInt(), params.width)
                    params.y = clampY(startY + (event.rawY - touchY).toInt(), currentHeight())
                    update()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    prefs.saveOverlayPosition(screenKey(), params.x, params.y)
                    true
                }
                else -> false
            }
        }
    }

    /** 拖动右下角手柄调整宽度和高度。 */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupResize() {
        var startW = 0
        var startH = 0
        var touchX = 0f
        var touchY = 0f
        handle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    wake()
                    startW = params.width
                    startH = currentHeight()
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val metrics = context.resources.displayMetrics
                    params.width = (startW + (event.rawX - touchX).toInt())
                        .coerceIn(minWidth(), maxOf(minWidth(), metrics.widthPixels - params.x))
                    params.height = (startH + (event.rawY - touchY).toInt())
                        .coerceIn(minHeight(), maxOf(minHeight(), metrics.heightPixels - params.y))
                    update()
                    scrollToEnd()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    prefs.saveOverlaySize(screenKey(), params.width, params.height)
                    true
                }
                else -> false
            }
        }
    }

    fun show() {
        if (shown) return
        layoutForScreen()
        wm.addView(frame, params)
        shown = true
    }

    fun hide() {
        if (!shown) return
        try {
            wm.removeView(frame)
        } catch (e: Exception) {
            // 已经移除
        }
        shown = false
    }

    fun setStatus(text: String) {
        // 开头的圆点按状态上色：正常聆听是绿色，其他（连接中、重连、报错）是黄色并把控件点亮
        val listening = text.startsWith("●")
        val shown = if (listening) text else "● $text"
        status.text = SpannableStringBuilder(shown).apply {
            setSpan(
                ForegroundColorSpan(if (listening) 0xFF3DD68C.toInt() else 0xFFFFC53D.toInt()),
                0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        if (!listening) wake()
    }

    /**
     * 点亮状态行、关闭按钮和调整手柄；几秒没碰就变淡，看视频时少一点干扰。
     * 只是变淡不是隐藏，位置不变，随时可以点。
     */
    private fun wake() {
        frame.removeCallbacks(dim)
        setControlsAlpha(1f)
        frame.postDelayed(dim, DIM_AFTER_MS)
    }

    private fun setControlsAlpha(alpha: Float) {
        for (v in listOfNotNull(status, closeButton, handle)) {
            v.animate().alpha(alpha).setDuration(250).start()
        }
    }

    fun setOriginal(text: String) {
        setTail(original, text.takeLast(150))
    }

    /** “正在说”的原文；空字符串 = 收起这一行。设置里关掉“显示原文”时不显示。 */
    fun setLive(text: String) {
        if (text.isEmpty() || !prefs.showOriginal) {
            live.visibility = View.GONE
        } else {
            live.visibility = View.VISIBLE
            setTail(live, text.takeLast(150), "▸ ")
        }
    }

    /** 临时译文；空字符串 = 收起这一行。 */
    fun setLiveTranslation(text: String) {
        if (text.isEmpty()) {
            liveTranslation.visibility = View.GONE
        } else {
            liveTranslation.visibility = View.VISIBLE
            setTail(liveTranslation, text.takeLast(80), "▸ ")
        }
    }

    fun setTranslation(previous: String, current: String) {
        // 只有一行时用正常颜色显示，不要把最新的一句显示成暗色
        if (current.isEmpty()) {
            translation.text = previous.takeLast(120)
        } else {
            val sb = SpannableStringBuilder()
            if (previous.isNotEmpty()) {
                sb.append(previous.takeLast(80))
                sb.setSpan(
                    ForegroundColorSpan(previousColor), 0, sb.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                sb.append("\n")
            }
            sb.append(current)
            translation.text = sb
        }
        scrollToEnd()
    }

    /**
     * 显示 text 的结尾部分：行数超过上限时去掉前面的字，直到放得下，保留最新说的内容。
     * （系统自带的“省略前面”只支持单行。）prefix 是每次都保留在最前面的标记。
     */
    private fun setTail(view: TextView, text: String, prefix: String = "") {
        view.text = prefix + text
        // 宽度已经确定时，文字一设好就排好版了，可以马上截；第一次显示时还没排版，等排好再截
        if (!trimToTail(view, prefix)) view.post { trimToTail(view, prefix) }
    }

    /** 返回 false = 还没排版，没法判断。 */
    private fun trimToTail(view: TextView, prefix: String): Boolean {
        val first = view.layout ?: return false
        if (first.lineCount <= SIDE_MAX_LINES) return true
        // 先按字的宽度估算：从结尾往前数，取大约能填满这几行的字（留一点余量给换行造成的空隙）
        val body = view.text.toString().removePrefix(prefix)
        val room = first.width * SIDE_MAX_LINES * 0.88f - view.paint.measureText("$prefix…")
        val keep = view.paint.breakText(body, false, room, null)
        view.text = prefix + "…" + body.takeLast(keep)
        // 估算偶尔还会多出一行：再按行去掉放不下的部分
        repeat(3) {
            val layout = view.layout ?: return true
            val lines = layout.lineCount
            val shown = view.text
            if (lines <= SIDE_MAX_LINES) return true
            val cut = (layout.getLineStart(lines - SIDE_MAX_LINES) + prefix.length + 1)
                .coerceIn(prefix.length + 1, shown.length)
            view.text = prefix + "…" + shown.subSequence(cut, shown.length)
        }
        return true
    }

    /** 字幕条调小、装不下全部文字时，滚到最后，始终显示最新的内容。 */
    private fun scrollToEnd() {
        translation.post {
            val layout = translation.layout ?: return@post
            val overflow = layout.height + translation.totalPaddingTop +
                translation.totalPaddingBottom - translation.height
            translation.scrollTo(0, overflow.coerceAtLeast(0))
        }
    }

    private fun update() {
        if (shown) wm.updateViewLayout(frame, params)
    }

    /** 没调过高度时窗口高度是自适应的，用实际显示的高度。 */
    private fun currentHeight(): Int =
        if (params.height > 0) params.height else frame.height.coerceAtLeast(minHeight())

    private fun layoutForScreen() {
        val metrics = context.resources.displayMetrics
        val screenW = metrics.widthPixels
        val screenH = metrics.heightPixels
        val margin = (12 * dp).toInt()
        // 这块屏幕（竖屏 / 横屏 / 折叠屏的外屏或内屏）上次保存的位置和大小
        val (savedX, savedY, savedW, savedH) = prefs.overlayGeometry(screenKey())

        params.width = if (savedW > 0) {
            savedW.coerceIn(minWidth(), maxOf(minWidth(), screenW))
        } else {
            minOf(screenW - 2 * margin, (720 * dp).toInt())
        }
        params.height = if (savedH > 0) {
            savedH.coerceIn(minHeight(), maxOf(minHeight(), (screenH * 0.9).toInt()))
        } else {
            WindowManager.LayoutParams.WRAP_CONTENT
        }
        params.x = clampX(if (savedX >= 0) savedX else (screenW - params.width) / 2, params.width)
        params.y = clampY(
            if (savedY >= 0) savedY else (screenH * 0.62).toInt(),
            if (params.height > 0) params.height else (120 * dp).toInt()
        )
    }

    /** 当前屏幕的标识（宽x高，像素）：位置和大小按它分别保存。 */
    private fun screenKey(): String {
        val metrics = context.resources.displayMetrics
        return "${metrics.widthPixels}x${metrics.heightPixels}"
    }

    private fun clampX(x: Int, width: Int): Int {
        val screenW = context.resources.displayMetrics.widthPixels
        return x.coerceIn(0, maxOf(0, screenW - width))
    }

    private fun clampY(y: Int, height: Int): Int {
        val screenH = context.resources.displayMetrics.heightPixels
        return y.coerceIn(0, maxOf(0, screenH - height))
    }

    private fun minWidth() = (160 * dp).toInt()
    private fun minHeight() = (72 * dp).toInt()

    companion object {
        private const val DIM_AFTER_MS = 4000L
        private const val DIM_ALPHA = 0.3f

        /** 字幕条的背景：深色圆角；不是全透明时加一圈很淡的描边，在暗画面上也能看出边界。设置页的预览也用它。 */
        /** 原文、“正在说”和临时译文各自最多占几行。 */
        private const val SIDE_MAX_LINES = 2

        fun barBackground(alpha: Int, density: Float): GradientDrawable = GradientDrawable().apply {
            setColor(Color.argb(alpha, 0x10, 0x12, 0x15))
            cornerRadius = 16 * density
            if (alpha > 0) setStroke(maxOf(1, density.toInt()), Color.argb(minOf(alpha, 0x33), 0xFF, 0xFF, 0xFF))
        }
    }
}
