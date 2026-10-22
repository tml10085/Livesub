package app.livesub

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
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
 * - 大小和位置会保存，下次启动沿用。没调过高度时，高度随文字自动变化。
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
    private var shown = false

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
        frame.background = GradientDrawable().apply {
            setColor(Color.argb(prefs.backgroundAlpha, 0x10, 0x12, 0x15))
            cornerRadius = 16 * dp
        }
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
        status.setTextColor(0xFF9E9E9E.toInt())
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
        topRow.addView(close)
        content.addView(topRow)

        val textEnd = pad / 2
        original.setTextColor(0xFFB8C4D0.toInt())
        original.textSize = textSizeSp * 0.68f
        if (transparent) original.setShadowLayer(shadowRadius, 0f, 1f, Color.BLACK)
        // 原文只占一行，超长时省略前面、保留最新说的部分，把位置留给中文
        original.setSingleLine(true)
        original.ellipsize = TextUtils.TruncateAt.START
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
        // 文字贴底：字幕条比文字高时文字在下方，装不下时系统也会优先显示最后几行
        translation.gravity = Gravity.BOTTOM or Gravity.START
        translation.text = "等待有人说话…"
        // 占满剩余高度：手动调过高度后，字幕区跟着变大变小
        content.addView(translation, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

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
                    prefs.overlayX = params.x
                    prefs.overlayY = params.y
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
                    prefs.overlayW = params.width
                    prefs.overlayH = params.height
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

    /** 横竖屏切换后，把大小和位置限制在新屏幕范围内。 */
    fun relayout() {
        if (!shown) return
        layoutForScreen()
        update()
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
        status.text = text
    }

    fun setOriginal(text: String) {
        original.text = text.takeLast(150)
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

        val savedW = prefs.overlayW
        params.width = if (savedW > 0) {
            savedW.coerceIn(minWidth(), maxOf(minWidth(), screenW))
        } else {
            minOf(screenW - 2 * margin, (720 * dp).toInt())
        }
        val savedH = prefs.overlayH
        params.height = if (savedH > 0) {
            savedH.coerceIn(minHeight(), maxOf(minHeight(), (screenH * 0.9).toInt()))
        } else {
            WindowManager.LayoutParams.WRAP_CONTENT
        }
        val savedX = prefs.overlayX
        params.x = clampX(if (savedX >= 0) savedX else (screenW - params.width) / 2, params.width)
        val savedY = prefs.overlayY
        params.y = clampY(
            if (savedY >= 0) savedY else (screenH * 0.62).toInt(),
            if (params.height > 0) params.height else (120 * dp).toInt()
        )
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
}
