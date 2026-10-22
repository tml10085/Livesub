package app.livesub

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * 快速模式的字幕逻辑（全部在主线程运行）。字幕只显示一句中文：
 * - 识别模型不断送来“临时结果”（正在说的部分，会变）和“定稿结果”（说完的部分）。
 * - 还没归档的定稿 + 正在说的临时结果合起来作为“当前这句”，边说边整句翻译，
 *   每次翻译带上一版译文，让模型只做必要的修改，减少闪动。
 * - 这句话说完（只剩定稿、没有临时结果）或定稿积累太长时，翻译这些定稿并归档，
 *   归档的原文→译文作为后面翻译的上下文。
 * - 同一时间只发一个翻译请求；碰到限速（HTTP 429）自动拉长间隔，成功后逐步恢复。
 */
class FastSubtitler(
    private val translator: TextTranslator,
    private val ui: Ui,
) {
    interface Ui {
        fun showSource(text: String)
        fun showTranslation(text: String)
        fun showStatus(text: String)
    }

    private val main = Handler(Looper.getMainLooper())
    /** 已归档的 原文→译文，作为上下文。 */
    private val history = ArrayDeque<Pair<String, String>>()
    /** 已定稿但还没归档的原文。 */
    private val pendingFinal = StringBuilder()
    private var interim = ""
    /** 当前这句上一次的译文，用于下一次翻译时少改动。归档后清空。 */
    private var draft = ""
    /** draft 对应的原文。 */
    private var draftSource = ""

    private var inFlight = false
    private var scheduled = false
    private var stopped = false
    private var lastRequestAt = 0L
    private var lastRequestedText = ""
    /** 每归档一次加 1；归档之前发出的整句译文回来时已经过期，直接丢掉。 */
    private var archiveSeq = 0
    private var minInterval = BASE_INTERVAL_MS
    private var throttled = false

    /** 连续说话太久还没定稿时调用，让识别模型立即定稿（由 CaptureService 接到识别连接上）。 */
    var onForceFinalize: (() -> Unit)? = null
    /** 当前这段没定稿的话从什么时候开始说的。 */
    private var speakingSince = 0L
    private var lastForceAt = 0L

    fun onInterim(text: String) {
        if (stopped) return
        val t = text.trim()
        if (t.isEmpty()) return
        interim = mergeInterim(interim, t)
        val now = SystemClock.uptimeMillis()
        if (speakingSince == 0L) speakingSince = now
        // AI 配音等几乎不停顿的语音：连续说超过 6 秒还没定稿，就主动让识别模型定稿
        if (now - speakingSince > FORCE_FINAL_AFTER_MS && now - lastForceAt > FORCE_FINAL_AFTER_MS) {
            lastForceAt = now
            onForceFinalize?.invoke()
        }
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
        speakingSince = 0L
        showSource()
        schedule()
    }

    /** 当前这句的全部原文：未归档的定稿 + 正在说的部分。 */
    private fun currentSource(): String = buildString {
        append(pendingFinal)
        if (interim.isNotEmpty()) {
            if (isNotEmpty()) append(' ')
            append(interim)
        }
    }

    /**
     * 要翻译的半句。太长时只取最后一段（从词与词之间的空格处截开），
     * 避免整段越来越长、翻译越来越慢直到超时。
     */
    private fun partialSource(): String {
        val full = currentSource()
        if (full.length <= MAX_PARTIAL_CHARS) return full
        val start = full.length - MAX_PARTIAL_CHARS
        val space = full.indexOf(' ', start)
        val cut = if (space in start until full.length - 1) space + 1 else start
        return full.substring(cut)
    }

    private fun showSource() {
        ui.showSource(currentSource().ifEmpty { history.lastOrNull()?.first.orEmpty() })
    }

    /** 该归档了：这句已经说完（没有临时结果），或者定稿积累太长。 */
    private fun shouldArchive(): Boolean =
        pendingFinal.isNotEmpty() && (interim.isEmpty() || pendingFinal.length >= ARCHIVE_CHARS)

    private fun schedule() {
        if (stopped || inFlight || scheduled) return
        // 定稿内容和刚翻译过的整句完全一样：直接用那版译文归档，不再发请求
        if (shouldArchive() && draft.isNotEmpty() && pendingFinal.toString() == draftSource) {
            LogStore.log("字幕", "定稿与上次翻译内容相同，直接复用译文归档")
            archive(draftSource, draft)
            return
        }
        val isArchive = shouldArchive()
        val text = if (isArchive) pendingFinal.toString() else partialSource()
        if (!worthRequesting(text, isArchive)) return
        val interval = if (isArchive) minInterval else maxOf(minInterval, PARTIAL_INTERVAL_MS)
        val delay = (lastRequestAt + interval - SystemClock.uptimeMillis()).coerceAtLeast(0L)
        scheduled = true
        main.postDelayed({
            scheduled = false
            fire()
        }, delay)
    }

    private fun fire() {
        if (stopped || inFlight) return
        // 等待期间情况可能变了，按现在的状态重新决定
        val isArchive = shouldArchive()
        val finalSnapshot = pendingFinal.toString()
        val text = if (isArchive) finalSnapshot else partialSource()
        if (!worthRequesting(text, isArchive)) return
        // 上一版译文只有在对应的原文和这次从同一处开始时才能当参考：
        // 因为太长提前归档、或半句太长被截掉开头时，覆盖范围不同，不传
        val draftForRequest = when {
            isArchive && interim.isNotEmpty() -> ""
            draftSource.isNotEmpty() && text.startsWith(draftSource.take(8)) -> draft
            else -> ""
        }

        inFlight = true
        lastRequestAt = SystemClock.uptimeMillis()
        lastRequestedText = text
        val seqAtRequest = archiveSeq

        translator.translate(
            text, history.toList(), partial = !isArchive, draft = draftForRequest,
            callback = object : TextTranslator.Callback {
                override fun onResult(translation: String) {
                    inFlight = false
                    if (stopped) return
                    // 成功后逐步恢复：每次缩短到 3/4，大约 10 次成功就回到正常速度
                    minInterval = (minInterval * 3 / 4).coerceAtLeast(BASE_INTERVAL_MS)
                    if (throttled && minInterval == BASE_INTERVAL_MS) {
                        throttled = false
                        ui.showStatus("● 快速模式 · 正在聆听")
                    }
                    if (isArchive) {
                        archive(finalSnapshot, translation)
                        return
                    }
                    if (seqAtRequest == archiveSeq) {
                        draft = translation
                        draftSource = text
                        ui.showTranslation(translation)
                    } else {
                        LogStore.log("字幕", "丢弃过期的半句译文")
                    }
                    // seq 变了：这段整句译文包含了已归档的内容，丢掉，等下一次
                    schedule()
                }

                override fun onModelSwitched(model: String, reason: String) {
                    if (stopped) return
                    ui.showStatus("翻译模型$reason，已换用 $model")
                }

                override fun onError(httpCode: Int, message: String) {
                    inFlight = false
                    if (stopped) return
                    throttled = true
                    when {
                        httpCode == 429 -> {
                            minInterval = (minInterval * 2).coerceAtMost(MAX_INTERVAL_MS)
                            ui.showStatus("免费额度限速中，字幕刷新变慢（${minInterval / 1000} 秒/次）")
                        }
                        message == "超时" -> {
                            // 超时本身已经等了很久，不再大幅拉长间隔，直接用最新内容重试
                            minInterval = (minInterval * 5 / 4).coerceAtMost(MAX_INTERVAL_MS)
                            ui.showStatus("翻译超时，正在用最新内容重试…")
                        }
                        else -> {
                            minInterval = (minInterval * 2).coerceAtMost(MAX_INTERVAL_MS)
                            ui.showStatus("翻译出错：${message.take(60)}")
                        }
                    }
                    LogStore.log("字幕", "翻译失败（$httpCode $message），间隔调到 $minInterval 毫秒")
                    // 允许用同样的内容重试
                    lastRequestedText = ""
                    schedule()
                }
            }
        )
    }

    /**
     * 正在说的半句至少要有几个字才值得翻译；说完的句子再短（比如“네”）也要翻译。
     * 和上次请求一模一样的内容不重复发。
     */
    private fun worthRequesting(text: String, isArchive: Boolean): Boolean {
        if (text.isEmpty() || text == lastRequestedText) return false
        return isArchive || text.length >= MIN_CHARS
    }

    /** 把一段定稿原文和它的译文归档，作为上下文，并显示这段译文。 */
    private fun archive(finalText: String, translation: String) {
        // 去掉已归档的定稿；翻译期间可能又来了新定稿，保留它们
        if (pendingFinal.startsWith(finalText)) {
            pendingFinal.delete(0, finalText.length)
            while (pendingFinal.isNotEmpty() && pendingFinal[0] == ' ') {
                pendingFinal.deleteCharAt(0)
            }
        } else {
            pendingFinal.setLength(0)
        }
        LogStore.log("字幕", "归档：${LogStore.clip(finalText, 80)} → ${LogStore.clip(translation, 80)}")
        history.addLast(finalText to translation)
        while (history.size > CONTEXT_SIZE) history.removeFirst()
        archiveSeq++
        draft = ""
        draftSource = ""
        lastRequestedText = ""
        ui.showTranslation(translation)
        schedule()
    }

    fun stop() {
        stopped = true
        main.removeCallbacksAndMessages(null)
        translator.stop()
    }

    companion object {
        private const val BASE_INTERVAL_MS = 800L
        /** 正在说的句子多久刷新一次译文。 */
        private const val PARTIAL_INTERVAL_MS = 1200L
        private const val MAX_INTERVAL_MS = 16_000L
        private const val MIN_CHARS = 3
        /** 一直说个不停时，定稿积累到这么长就先归档一段，避免整句越来越长。 */
        private const val ARCHIVE_CHARS = 60
        private const val CONTEXT_SIZE = 3
        /** 连续说话多久还没定稿，就主动让识别模型定稿。 */
        private const val FORCE_FINAL_AFTER_MS = 6000L
        /** 半句翻译最多取多少字（太长会让翻译变慢、超时）。 */
        private const val MAX_PARTIAL_CHARS = 100
    }
}
