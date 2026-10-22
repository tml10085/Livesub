package app.livesub

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/** 浮在所有 App 上方、可上下拖动的字幕条。 */
class SubtitleOverlay(
    private val context: Context,
    private val prefs: Prefs,
    private val onClose: () -> Unit,
) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val dp = context.resources.displayMetrics.density

    private val root = LinearLayout(context)
    private val status = TextView(context)
    private val original = TextView(context)
    private val translation = TextView(context)
    private var shown = false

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
        root.orientation = LinearLayout.VERTICAL
        root.background = GradientDrawable().apply {
            setColor(Color.argb(prefs.backgroundAlpha, 0x10, 0x12, 0x15))
            cornerRadius = 16 * dp
        }
        root.setPadding(pad, pad / 3, pad / 2, pad)

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        status.setTextColor(0xFF9E9E9E.toInt())
        status.textSize = 11f
        status.setSingleLine(true)
        topRow.addView(
            status,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        // 关闭按钮：触摸区域 40dp，方便点中
        val close = TextView(context).apply {
            text = "✕"
            setTextColor(0xCCFFFFFF.toInt())
            textSize = 16f
            gravity = Gravity.CENTER
            minWidth = (40 * dp).toInt()
            minHeight = (32 * dp).toInt()
            setOnClickListener { onClose() }
        }
        topRow.addView(close)
        root.addView(topRow)

        val textEnd = pad / 2
        original.setTextColor(0xFFB8C4D0.toInt())
        original.textSize = textSizeSp * 0.68f
        // 原文只占一行，超长时省略前面、保留最新说的部分，把位置留给中文
        original.setSingleLine(true)
        original.ellipsize = TextUtils.TruncateAt.START
        original.setPadding(0, 0, textEnd, (2 * dp).toInt())
        original.visibility = if (prefs.showOriginal) View.VISIBLE else View.GONE
        root.addView(original)

        translation.setTextColor(Color.WHITE)
        translation.textSize = textSizeSp
        translation.typeface = Typeface.DEFAULT_BOLD
        translation.setLineSpacing(0f, 1.15f)
        translation.setShadowLayer(4f, 0f, 1f, Color.BLACK)
        translation.setPadding(0, 0, textEnd, 0)
        translation.text = "等待有人说话…"
        root.addView(translation)

        params.gravity = Gravity.TOP or Gravity.START
        setupDrag()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDrag() {
        var startY = 0
        var touchY = 0f
        root.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startY = params.y
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.y = clampY(startY + (event.rawY - touchY).toInt())
                    if (shown) wm.updateViewLayout(root, params)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    prefs.overlayY = params.y
                    true
                }
                else -> false
            }
        }
    }

    fun show() {
        if (shown) return
        layoutForScreen()
        wm.addView(root, params)
        shown = true
    }

    /** 横竖屏切换后重新计算宽度和位置。 */
    fun relayout() {
        if (!shown) return
        layoutForScreen()
        wm.updateViewLayout(root, params)
    }

    fun hide() {
        if (!shown) return
        try {
            wm.removeView(root)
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
        // 只有一行时用白色显示，不要把最新的一句显示成灰色
        if (current.isEmpty()) {
            translation.text = previous.takeLast(120)
            return
        }
        val sb = SpannableStringBuilder()
        if (previous.isNotEmpty()) {
            sb.append(previous.takeLast(80))
            sb.setSpan(
                ForegroundColorSpan(0xFFBDBDBD.toInt()), 0, sb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            if (current.isNotEmpty()) sb.append("\n")
        }
        sb.append(current)
        translation.text = sb
    }

    private fun layoutForScreen() {
        val metrics = context.resources.displayMetrics
        val margin = (12 * dp).toInt()
        params.width = minOf(metrics.widthPixels - 2 * margin, (720 * dp).toInt())
        params.x = (metrics.widthPixels - params.width) / 2
        val saved = prefs.overlayY
        params.y = clampY(if (saved >= 0) saved else (metrics.heightPixels * 0.62).toInt())
    }

    private fun clampY(y: Int): Int {
        val height = context.resources.displayMetrics.heightPixels
        return y.coerceIn(0, maxOf(0, height - (120 * dp).toInt()))
    }
}
