package app.livesub

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * 快速模式的字幕逻辑（全部在主线程运行）：
 * - 识别模型不断送来“临时结果”（正在说的半句，会变）和“定稿结果”（说完的一句）。
 * - 定稿的句子优先翻译，翻好后变成上一行，作为后面翻译的上下文。
 * - 没有待翻译的定稿时，翻译正在说的半句，显示在当前行，之后会被更新。
 * - 同一时间只发一个翻译请求；碰到限速（HTTP 429）自动拉长间隔。
 */
class FastSubtitler(
    private val translator: TextTranslator,
    private val ui: Ui,
) {
    interface Ui {
        fun showSource(text: String)
        fun showTranslation(previous: String, current: String)
        fun showStatus(text: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private val history = ArrayDeque<Pair<String, String>>()
    private val pendingFinal = StringBuilder()
    private var interim = ""
    private var previousLine = ""
    private var currentLine = ""

    private var inFlight = false
    private var scheduled = false
    private var stopped = false
    private var lastRequestAt = 0L
    private var lastInterimRequested = ""
    private var minInterval = BASE_INTERVAL_MS
    private var throttled = false

    fun onInterim(text: String) {
        if (stopped) return
        val t = text.trim()
        if (t.isEmpty()) return
        interim = mergeInterim(interim, t)
        showSource()
        schedule()
    }

    // 官方文档没说临时结果是“整句到目前为止”（覆盖）还是“新增的片段”（追加）。
    // 按常见做法先当作覆盖；如果连续几次新结果都明显像片段，就改成追加。
    private var cumulativeVotes = 0
    private var deltaVotes = 0
    private var appendMode = false

    private fun mergeInterim(old: String, new: String): String {
        if (old.isEmpty()) return new
        val head = old.take(4)
        if (new.startsWith(head)) {
            cumulativeVotes++
        } else if (new.length < old.length) {
            deltaVotes++
        }
        if (!appendMode && deltaVotes >= 3 && deltaVotes > cumulativeVotes * 2) appendMode = true
        return if (appendMode) "$old $new".takeLast(300) else new
    }

    fun onFinal(text: String) {
        if (stopped) return
        val t = text.trim()
        if (t.isEmpty()) return
        if (pendingFinal.isNotEmpty()) pendingFinal.append(' ')
        pendingFinal.append(t)
        interim = ""
        lastInterimRequested = ""
        showSource()
        schedule()
    }

    private fun showSource() {
        val src = buildString {
            append(pendingFinal)
            if (interim.isNotEmpty()) {
                if (isNotEmpty()) append(' ')
                append(interim)
            }
        }
        ui.showSource(src.ifEmpty { history.lastOrNull()?.first.orEmpty() }.takeLast(80))
    }

    private fun schedule() {
        if (stopped || inFlight || scheduled) return
        val hasFinal = pendingFinal.isNotEmpty()
        val interimWorthIt = interim.length >= MIN_INTERIM_CHARS && interim != lastInterimRequested
        if (!hasFinal && !interimWorthIt) return
        val interval = if (hasFinal) minInterval else maxOf(minInterval, INTERIM_INTERVAL_MS)
        val delay = (lastRequestAt + interval - SystemClock.uptimeMillis()).coerceAtLeast(0L)
        scheduled = true
        main.postDelayed({
            scheduled = false
            fire()
        }, delay)
    }

    private fun fire() {
        if (stopped || inFlight) return
        val finalText = pendingFinal.toString()
        val isFinal = finalText.isNotEmpty()
        val text = if (isFinal) finalText else interim
        if (text.isEmpty() || (!isFinal && text == lastInterimRequested)) return

        inFlight = true
        lastRequestAt = SystemClock.uptimeMillis()
        if (!isFinal) lastInterimRequested = text

        translator.translate(text, history.toList(), partial = !isFinal, object : TextTranslator.Callback {
            override fun onResult(translation: String) {
                inFlight = false
                if (stopped) return
                minInterval = (minInterval - 250).coerceAtLeast(BASE_INTERVAL_MS)
                if (throttled && minInterval == BASE_INTERVAL_MS) {
                    throttled = false
                    ui.showStatus("● 快速模式 · 正在聆听")
                }
                if (isFinal) {
                    // 去掉已翻译的定稿；翻译期间可能又来了新定稿，保留它们
                    if (pendingFinal.startsWith(finalText)) {
                        pendingFinal.delete(0, finalText.length)
                        while (pendingFinal.isNotEmpty() && pendingFinal[0] == ' ') {
                            pendingFinal.deleteCharAt(0)
                        }
                    } else {
                        pendingFinal.setLength(0)
                    }
                    history.addLast(finalText to translation)
                    while (history.size > CONTEXT_SIZE) history.removeFirst()
                    previousLine = translation
                    currentLine = ""
                } else if (interim.isNotEmpty() || pendingFinal.isNotEmpty()) {
                    // 半句的译文；如果这期间这句话已经定稿，就不再显示旧的半句
                    currentLine = translation
                }
                ui.showTranslation(previousLine, currentLine)
                schedule()
            }

            override fun onError(httpCode: Int, message: String) {
                inFlight = false
                if (stopped) return
                throttled = true
                if (httpCode == 429) {
                    minInterval = (minInterval * 2).coerceAtMost(MAX_INTERVAL_MS)
                    ui.showStatus("免费额度限速中，字幕刷新变慢（${minInterval / 1000} 秒/次）")
                } else {
                    minInterval = (minInterval * 2).coerceAtMost(MAX_INTERVAL_MS)
                    ui.showStatus("翻译出错：${message.take(60)}")
                }
                // 半句失败不要紧，下次用新的半句重试
                if (!isFinal) lastInterimRequested = ""
                schedule()
            }
        })
    }

    fun stop() {
        stopped = true
        main.removeCallbacksAndMessages(null)
        translator.stop()
    }

    companion object {
        private const val BASE_INTERVAL_MS = 1000L
        private const val INTERIM_INTERVAL_MS = 1800L
        private const val MAX_INTERVAL_MS = 16_000L
        private const val MIN_INTERIM_CHARS = 4
        private const val CONTEXT_SIZE = 3
    }
}
