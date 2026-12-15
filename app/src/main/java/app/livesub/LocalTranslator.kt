package app.livesub

import android.content.Context
import android.os.SystemClock
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 本地翻译：在手机上用 Hy-MT3 StreamRevise（llama.cpp）翻译本地识别出的原文。
 *
 * 两种活，都在同一个翻译线程上做：
 * - 正式译文（formal）：一段原文定下来后，用普通翻译提示整段翻一次。按顺序排队，优先做。
 * - 临时译文（live）：“正在说”的半句话，用 StreamRevise 的流式提示翻，参考这一段上一版的译文，
 *   尽量沿用已经显示的开头，字幕不乱跳。只翻最新的：算的时候原文又变了，中间的版本直接跳过。
 *
 * 手机算得太慢（临时译文一次要好几秒）时自动停掉临时译文，只出正式译文。
 * 单次翻译超过时限就中止，免得卡住后面的句子。正式译文积压太多时丢掉最旧的，字幕不越拖越晚。
 * 一段话说完时，正在算的这一段的临时译文马上中止（结果反正不显示了），让正式译文早点开始。
 */
class LocalTranslator(
    private val engine: Engine,
    private val target: Target,
    private val callback: Callback,
    private val log: (String) -> Unit = { LogStore.log("翻译", it) },
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    private val formalTimeoutMs: Long = FORMAL_TIMEOUT_MS,
    private val liveTimeoutMs: Long = LIVE_TIMEOUT_MS,
) {
    /** 翻译引擎；测试时可以换掉。 */
    interface Engine {
        /** 加载模型；成功返回空字符串，失败返回原因。 */
        fun load(): String

        fun generate(prompt: String, maxTokens: Int): LlamaNative.Result

        /** 任何线程都可以调用：让正在进行（或下一次）的 generate 尽快结束，直到 clearAbort。 */
        fun abort()

        /** 翻译线程在每次 generate 之前调用：清掉之前的中止。 */
        fun clearAbort() {}

        fun free()

        /** 日志里显示的说明。 */
        fun describe(): String = ""
    }

    interface Callback {
        fun onReady()

        /** 正式译文；翻译失败或超时时 translation 为空。 */
        fun onFormal(original: String, translation: String)

        fun onLive(segment: Int, translation: String)

        fun onFatal(message: String)
    }

    /** 目标语言：中文名（用在中文提示里）和英文名（用在英文提示里）。 */
    class Target(val zhName: String, val enName: String, val chinese: Boolean)

    private val lock = Object()
    private val formalQueue = ArrayDeque<String>()
    private var liveText: String? = null
    private var liveSegment = 0
    private var stopped = false
    private var thread: Thread? = null
    /** 翻译线程正在算的是不是临时译文、哪一段的（-1 = 不是临时译文）。在 lock 里读写。 */
    private var runningLiveSegment = -1
    /** 正在算的临时译文是被主动中止的（不是太慢）：不算进“手机太慢”的统计。在 lock 里读写。 */
    private var liveCancelled = false

    // 只在翻译线程上用
    /** 最近几段正式原文，给流式提示当上下文。 */
    private val context = ArrayDeque<String>()
    private var chainSegment = -1
    private var chainPrev: String? = null
    /** chainPrev 是从哪一版原文翻出来的。 */
    private var chainPrevSource = ""
    private var chainLastText = ""

    @Volatile var liveDisabled = false
        private set
    private val liveTimes = ArrayDeque<Long>()

    /** 正在进行的一次翻译从什么时候开始、时限多少；0 = 没有在翻。看门狗用。 */
    @Volatile private var callStarted = 0L
    @Volatile private var callLimit = 0L
    private val watchdog = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "MtWatchdog").apply { isDaemon = true } }

    // 统计（翻译线程上更新，定时写日志）
    private var statFormal = ArrayList<Long>()
    private var statLive = ArrayList<Long>()
    private var statSkipped = 0
    private var statPrompt = 0L
    private var statComputed = 0L
    private var statSince = 0L

    fun start() {
        statSince = clock()
        thread = Thread({ run() }, "LocalTranslate").also { it.start() }
        watchdog.scheduleWithFixedDelay({ checkTimeout() }, 500, 500, TimeUnit.MILLISECONDS)
    }

    /** 一段原文定下来了：排队翻译。 */
    fun formal(original: String) {
        val t = original.trim()
        if (t.isEmpty()) return
        synchronized(lock) {
            if (stopped) return
            while (formalQueue.size >= MAX_FORMAL_BACKLOG) {
                log("正式译文积压太多，丢掉最旧的一句：${LogStore.clip(formalQueue.removeFirst())}")
            }
            formalQueue.addLast(t)
            cancelLive()
            lock.notifyAll()
        }
    }

    /** “正在说”的文字更新了（segment：第几段，换了一段要换号）。 */
    fun live(segment: Int, text: String) {
        val t = text.trim()
        synchronized(lock) {
            if (stopped || liveDisabled) return
            if (liveText != null) statSkipped++
            liveSegment = segment
            liveText = if (letters(t) >= MIN_LIVE_LETTERS) t else null
            lock.notifyAll()
        }
    }

    /** 这一段说完了：还没翻的临时译文不要了。 */
    fun endLive(segment: Int) {
        synchronized(lock) {
            if (liveSegment == segment) liveText = null
            if (runningLiveSegment == segment) cancelLive()
        }
    }

    /** 中止正在算的临时译文（在 lock 里调用）。 */
    private fun cancelLive() {
        if (runningLiveSegment < 0 || liveCancelled) return
        liveCancelled = true
        engine.abort()
    }

    fun stop() {
        synchronized(lock) {
            stopped = true
            formalQueue.clear()
            liveText = null
            lock.notifyAll()
        }
        engine.abort()
        watchdog.shutdownNow()
        // 不等翻译线程结束（stop 在主线程上调用，等的话界面会卡住）：它看到中止后自己释放模型。
        // 紧接着开始的下一次翻译不会被它影响：模型同一时间只有一个，旧线程只释放它自己加载的那个（见 LlamaEngine）
        thread?.interrupt()
        thread = null
    }

    private fun run() {
        val loadStart = clock()
        val error = try {
            engine.load()
        } catch (e: Throwable) {
            e.message ?: e.javaClass.simpleName
        }
        if (error.isNotEmpty()) {
            if (!isStopped()) callback.onFatal(tr(R.string.err_mt_load, error))
            engine.free()
            return
        }
        log("本地翻译：${engine.describe()}，加载用了 ${(clock() - loadStart) / 100 / 10.0} 秒")
        if (isStopped()) {
            engine.free()
            return
        }
        callback.onReady()
        try {
            loop()
        } catch (e: Throwable) {
            // 内存不够（OutOfMemoryError）等：线程要结束了，告诉上层，别让界面一直显示“正在聆听”却不出译文
            log("翻译线程出错：${e.javaClass.simpleName}: ${e.message}")
            if (!isStopped()) callback.onFatal(tr(R.string.err_mt, e.message ?: e.javaClass.simpleName))
        } finally {
            engine.free()
        }
    }

    private fun isStopped() = synchronized(lock) { stopped }

    private fun loop() {
        while (true) {
            var formalText: String? = null
            var live: String? = null
            var seg = 0
            synchronized(lock) {
                while (!stopped && formalQueue.isEmpty() && liveText == null) {
                    try {
                        lock.wait()
                    } catch (e: InterruptedException) {
                        return
                    }
                }
                if (stopped) return
                if (formalQueue.isNotEmpty()) {
                    formalText = formalQueue.removeFirst()
                } else {
                    live = liveText
                    seg = liveSegment
                    liveText = null
                }
            }
            val f = formalText
            if (f != null) translateFormal(f) else live?.let { translateLive(seg, it) }
            maybeLogStats()
        }
    }

    private fun translateFormal(original: String) {
        val r = call(Prompts.plain(target, original), formalTimeoutMs)
        val translation = r?.let { Prompts.firstLine(it.text) }.orEmpty()
        if (r != null) statFormal.add(r.totalMs)
        when {
            r == null -> log("正式译文失败：${LogStore.clip(original)}")
            r.aborted -> log("正式译文超时（${r.totalMs / 1000.0} 秒）：${LogStore.clip(original)}")
            else -> log("译文（${r.totalMs} 毫秒）：${LogStore.clip(translation)}")
        }
        if (isStopped()) return
        callback.onFormal(original, if (r?.aborted == true) "" else translation)
        context.addLast(original)
        while (context.size > CONTEXT_LINES) context.removeFirst()
    }

    private fun translateLive(segment: Int, text: String) {
        if (segment != chainSegment) {
            chainSegment = segment
            chainPrev = null
            chainLastText = ""
        }
        if (text == chainLastText) return
        // 本地识别每次整段重认，开头常被改掉（“만약 또 우리”→“많은 또 우리”）。开头变了还把上一版译文给模型，
        // 它会照着沿用旧的开头，错的半句一直挂着；所以只在原文开头没变、只是往后长时才带上一版译文。
        val previous = chainPrev?.takeIf { Prompts.sameStart(chainPrevSource, text) }
        val r = call(Prompts.stream(target, text, context.toList(), previous), liveTimeoutMs, segment)
        val cancelled = synchronized(lock) { liveCancelled.also { liveCancelled = false } }
        if (r == null) return
        if (r.aborted) {
            if (cancelled) {
                // 这一段说完了，正式译文要开始算：不是手机慢
                chainLastText = ""
                return
            }
            log("临时译文超时（${r.totalMs / 1000.0} 秒），跳过")
            noteLiveTime(r.totalMs)
            return
        }
        noteLiveTime(r.totalMs)
        if (liveDisabled) return
        val translation = Prompts.clean(r.text)
        chainLastText = text
        if (translation.isEmpty()) return
        chainPrev = translation
        chainPrevSource = text
        val current = synchronized(lock) { !stopped && liveSegment == segment }
        if (current) callback.onLive(segment, translation)
    }

    /** 跑一次翻译；出错或已经停止返回 null。liveSegment：临时译文是哪一段的（正式译文为 -1）。 */
    private fun call(prompt: String, limit: Long, liveSegment: Int = -1): LlamaNative.Result? {
        // 清掉上一次的中止，并在同一个锁里记下现在算的是什么：之后来的中止（停止、这一段说完）一定落在这一次上
        synchronized(lock) {
            if (stopped) return null
            engine.clearAbort()
            runningLiveSegment = liveSegment
            liveCancelled = false
        }
        callLimit = limit
        val started = clock()
        callStarted = started
        return try {
            val r = engine.generate(prompt, MAX_TOKENS)
            statPrompt += r.promptTokens
            statComputed += r.computed
            r
        } catch (e: Exception) {
            // 还在读提示时就被看门狗中止：当作超时（算进用时，好判断手机是不是太慢）
            if (e.message == ABORTED) return LlamaNative.Result("", 0, 0, clock() - started, 0, 0, true)
            log("翻译出错：${e.message ?: e.javaClass.simpleName}")
            null
        } finally {
            callStarted = 0L
            synchronized(lock) { runningLiveSegment = -1 }
        }
    }

    private fun checkTimeout() {
        val started = callStarted
        if (started != 0L && clock() - started > callLimit) {
            callStarted = 0L
            engine.abort()
        }
    }

    /** 记下临时译文的用时；最近几次的中位数太长，说明这台手机算不过来，停掉临时译文。 */
    private fun noteLiveTime(ms: Long) {
        statLive.add(ms)
        liveTimes.addLast(ms)
        while (liveTimes.size > SLOW_WINDOW) liveTimes.removeFirst()
        if (liveTimes.size < SLOW_WINDOW) return
        val median = liveTimes.sorted()[liveTimes.size / 2]
        if (median > SLOW_LIVE_MS) {
            liveDisabled = true
            synchronized(lock) { liveText = null }
            log("临时译文最近每次要 ${median / 100 / 10.0} 秒，这台手机算不过来，停用临时译文，只出正式译文")
            callback.onLive(chainSegment, "")
        }
    }

    private fun maybeLogStats() {
        val now = clock()
        if (now - statSince < STAT_INTERVAL_MS) return
        fun median(l: List<Long>) = if (l.isEmpty()) "-" else "${l.sorted()[l.size / 2] / 100 / 10.0} 秒"
        val reuse = if (statPrompt > 0) 100 - statComputed * 100 / statPrompt else 0
        log(
            "本地翻译：正式 ${statFormal.size} 次（中位 ${median(statFormal)}），" +
                "临时 ${statLive.size} 次（中位 ${median(statLive)}），跳过 $statSkipped 个中间版本，缓存复用 $reuse%" +
                if (liveDisabled) "，临时译文已停用" else ""
        )
        statFormal = ArrayList()
        statLive = ArrayList()
        statSkipped = 0
        statPrompt = 0
        statComputed = 0
        statSince = now
    }

    private fun letters(s: String) = s.count { it.isLetterOrDigit() }

    /** 提示词。Hy-MT3 的官方格式和 StreamRevise 的流式格式。 */
    object Prompts {
        private const val BEGIN = "<｜hy_begin▁of▁sentence｜><｜hy_User｜>"
        private const val END = "<｜hy_Assistant｜>"

        fun plain(target: Target, text: String): String = BEGIN + (
            if (target.chinese) {
                "将以下文本翻译为${target.zhName}，注意只需要输出翻译后的结果，不要额外解释：\n\n$text"
            } else {
                "Translate the following segment into ${target.enName}, without additional explanation.\n\n$text"
            }
            ) + END

        fun stream(target: Target, text: String, context: List<String>, previous: String?): String {
            val sb = StringBuilder(BEGIN)
            sb.append("【背景信息】\n这是实时语音字幕翻译：结合上下文与上一版译文，尽量沿用仍然正确的前缀；进行中可输出半句且不猜后文，本句结束时补全结尾。\n\n")
            if (context.isNotEmpty()) sb.append("前文上下文：\n").append(context.joinToString("\n")).append("\n\n")
            if (!previous.isNullOrEmpty()) sb.append("上一版译文：\n").append(previous).append("\n\n")
            sb.append("状态：进行中\n\n请结合背景信息将以下文本翻译为").append(target.zhName)
            sb.append("，注意只需要输出翻译后的结果，不要额外解释。\n\n【待翻译文本】\n").append(text)
            return sb.append(END).toString()
        }

        /** 新一版原文是不是沿用了旧一版的开头（只比字母和数字，旧版至少 80% 原样保留）。 */
        fun sameStart(old: String, new: String): Boolean {
            val a = old.filter { it.isLetterOrDigit() }
            val b = new.filter { it.isLetterOrDigit() }
            if (a.isEmpty()) return false
            var n = 0
            while (n < a.length && n < b.length && a[n] == b[n]) n++
            return n * 5 >= a.length * 4
        }

        /** 模型输出只要第一行。 */
        fun firstLine(raw: String): String =
            raw.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()

        /** 流式提示的输出：偶尔会把提示里的字段（“状态：进行中”）当成译文输出，整个丢掉。 */
        fun clean(raw: String): String {
            val line = firstLine(raw)
            if (LEAKS.any { line.contains(it) }) return ""
            return line
        }

        private val LEAKS = listOf("状态：", "状态:", "【背景信息】", "【待翻译文本】", "上一版译文", "前文上下文")
    }

    companion object {
        private const val MAX_TOKENS = 160
        /** 太短的半句（一两个字母）不翻。 */
        private const val MIN_LIVE_LETTERS = 2
        private const val CONTEXT_LINES = 3
        private const val FORMAL_TIMEOUT_MS = 15_000L
        private const val LIVE_TIMEOUT_MS = 6_000L
        /** 最近 SLOW_WINDOW 次临时译文的中位数超过这么久，就停用临时译文。 */
        private const val SLOW_LIVE_MS = 2_500L
        private const val SLOW_WINDOW = 7
        private const val STAT_INTERVAL_MS = 30_000L
        /** 正式译文最多积压几句：再多说明手机翻不过来，丢掉最旧的，免得字幕落后越来越多。 */
        private const val MAX_FORMAL_BACKLOG = 3
        /** 引擎在读提示时被中止，报的错误（llama_jni.cpp 里的 "!中止"）。 */
        const val ABORTED = "中止"

        /** 用 llama.cpp 和下载好的 StreamRevise 模型。 */
        fun llamaEngine(context: Context): Engine = LlamaEngine(context.applicationContext)
    }
}

/**
 * llama.cpp 引擎。native 那边同一时间只有一个模型（全局的）：加载、翻译、释放都在 LlamaNative 上加锁。
 *
 * 快速“停止→开始”时，上一次的翻译线程可能还没退出，新一次已经加载好了模型。
 * 记下模型现在归谁（owner）：旧线程最后释放时，模型已经是新一次的了，就不动它，
 * 否则新一次每句都会报“模型没有加载”。
 */
private class LlamaEngine(private val context: Context) : LocalTranslator.Engine {
    private val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)

    override fun load(): String {
        if (!LlamaNative.available) return tr(R.string.err_mt_unsupported)
        val model = LocalAsrModel.TRANSLATION
        if (!model.isReady(context)) return tr(R.string.err_mt_not_downloaded)
        return synchronized(LlamaNative) {
            // 加载前 native 会先释放旧模型
            owner = null
            LlamaNative.load(
                context.applicationInfo.nativeLibraryDir,
                model.file(context, model.files[0].name).absolutePath,
                threads, N_CTX,
            ).also { if (it.isEmpty()) owner = this }
        }
    }

    override fun generate(prompt: String, maxTokens: Int): LlamaNative.Result =
        synchronized(LlamaNative) {
            if (owner !== this) throw IllegalStateException("模型已经换给新的一次翻译")
            LlamaNative.parse(LlamaNative.generate(prompt, maxTokens))
        }

    // 中止标志也是全局的：只动自己的模型，旧线程不要清掉或设上新一次的中止
    override fun abort() {
        if (LlamaNative.available && owner === this) LlamaNative.abort()
    }

    override fun clearAbort() {
        if (LlamaNative.available && owner === this) LlamaNative.clearAbort()
    }

    override fun free() {
        if (!LlamaNative.available) return
        synchronized(LlamaNative) {
            if (owner !== this) return
            owner = null
            LlamaNative.free()
        }
    }

    override fun describe() = "${LocalAsrModel.TRANSLATION.name}，$threads 线程"

    companion object {
        /**
         * 上下文长度（记号）。最长的提示（背景说明 + 3 句上文 + 上一版译文 + 12 秒的原文）约 400 个记号，
         * 加上最多 160 个输出记号，1024 够用；比原来的 2048 少占一半 KV 缓存内存。
         */
        private const val N_CTX = 1024

        /** 现在 native 里的模型是哪个 LlamaEngine 加载的。在 LlamaNative 锁里读写。 */
        @Volatile private var owner: LlamaEngine? = null
    }
}
