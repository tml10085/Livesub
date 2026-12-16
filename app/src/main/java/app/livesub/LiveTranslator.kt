package app.livesub

import android.os.SystemClock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 临时译文：把“正在说”的半句话交给很快的文字翻译模型（qwen-mt-flash）反复翻译，
 * 让人在一句话说完之前就能看到大概意思。准确的整句译文仍由同传给出，到了以后显示在上面。
 *
 * - 同一时间只有一个请求；请求期间原文又变了，回来后只翻最新的，不排队。
 * - 一段说完、换到下一段后，上一段迟到的结果直接丢掉。
 * - 连续失败或 Key 没有权限时自动停用，不影响正式翻译。
 *
 * translate 可以替换，方便测试；默认发 HTTP 请求。
 */
class LiveTranslator(
    private val minGapMs: Long = MIN_GAP_MS,
    private val log: (String) -> Unit = { LogStore.log("临时", it) },
    private val onResult: (String) -> Unit,
    /** 遇到“请求太频繁”（429）时暂停多久。 */
    private val rateLimitPauseMs: Long = RATE_LIMIT_PAUSE_MS,
    private val translate: (String) -> String,
) {
    private val lock = Object()
    private var pending: String? = null
    private var lastSent = ""
    /** 第几段；一段说完后下一次更新算新的一段。 */
    private var segment = 0
    private var segmentDone = false
    private var stopped = false
    private var failures = 0
    @Volatile var disabled = false
        private set
    private var thread: Thread? = null

    fun start() {
        thread = Thread({ run() }, "LiveTranslate").also { it.start() }
    }

    /** “正在说”的文字更新了。done = 这一段说完了（最后再翻一次）。 */
    fun update(text: String, done: Boolean) {
        synchronized(lock) {
            if (stopped || disabled) return
            if (segmentDone) {
                segment++
                lastSent = ""
            }
            segmentDone = done
            val t = text.trim()
            // 还在说的时候，太短的片段先不翻；说完了的短句（“네”“안녕”）照常翻
            if (t.isEmpty() || (!done && t.length < MIN_CHARS) || t == lastSent) return
            pending = t
            lock.notifyAll()
        }
    }

    /** 前面的内容作废（已经有正式译文了）：还在路上的结果不要了，之后的文字算新的一段。 */
    fun reset() {
        synchronized(lock) {
            segment++
            segmentDone = false
            lastSent = ""
            pending = null
        }
    }

    fun stop() {
        synchronized(lock) {
            stopped = true
            pending = null
            lock.notifyAll()
        }
        thread?.interrupt()
        thread = null
    }

    private fun run() {
        while (true) {
            val text: String
            val seg: Int
            synchronized(lock) {
                while (!stopped && pending == null) {
                    try {
                        lock.wait()
                    } catch (e: InterruptedException) {
                        return
                    }
                }
                if (stopped) return
                text = pending!!
                pending = null
                lastSent = text
                seg = segment
            }
            val started = SystemClock.elapsedRealtime()
            var result = ""
            var error: Exception? = null
            try {
                result = translate(text).trim()
            } catch (e: Exception) {
                error = e
            }
            val took = SystemClock.elapsedRealtime() - started
            val current = synchronized(lock) {
                if (stopped) return
                seg == segment
            }
            var extraWait = 0L
            if (error != null && isRateLimit(error)) {
                // 请求太频繁（429）：歇一会儿再继续，不算失败，也不停用
                log("请求太频繁，暂停 ${rateLimitPauseMs / 1000.0} 秒")
                extraWait = rateLimitPauseMs
            } else if (error != null) {
                if (!onError(error)) return
            } else {
                failures = 0
                log("译文（$took 毫秒${if (current) "" else "，已过期"}）：${LogStore.clip(result)}")
                if (current && result.isNotEmpty()) onResult(result)
            }
            // 两次请求之间至少隔一会儿，免得每多一个字就翻一次
            val wait = minGapMs + extraWait - (SystemClock.elapsedRealtime() - started)
            if (wait > 0) {
                try {
                    Thread.sleep(wait)
                } catch (e: InterruptedException) {
                    return
                }
            }
        }
    }

    /** 返回 false = 不再继续。 */
    private fun onError(e: Exception): Boolean {
        failures++
        val why = e.message ?: e.javaClass.simpleName
        val fatal = e is PermanentError || TlsCheck.isCertError(e)
        if (fatal || failures >= MAX_FAILURES) {
            disabled = true
            synchronized(lock) { pending = null }
            log("临时译文停用（${if (fatal) why else "连续 $failures 次失败，最后一次：$why"}）；正式译文不受影响")
            onResult("")
            return false
        }
        log("翻译失败（第 $failures 次）：$why")
        return true
    }

    private fun isRateLimit(e: Exception) = (e.message ?: "").startsWith("HTTP 429")

    /** 重试也没用的错误：Key 无效、没有权限、模型不存在等。 */
    class PermanentError(message: String) : Exception(message)

    companion object {
        const val MODEL = "qwen-mt-flash"
        /** 两次请求至少隔 0.8 秒：阿里对这个接口有每分钟请求数上限，0.5 秒时撞上过（HTTP 429）。 */
        private const val MIN_GAP_MS = 800L
        private const val RATE_LIMIT_PAUSE_MS = 3000L
        /** 太短的片段（一两个字）翻出来没有意义，等多说一点再翻。 */
        private const val MIN_CHARS = 3
        private const val MAX_FAILURES = 5

        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
        private val HOSTS = arrayOf("https://dashscope.aliyuncs.com", "https://dashscope-intl.aliyuncs.com")
        private val SOURCE_NAMES = mapOf("ko" to "Korean", "ja" to "Japanese", "en" to "English", "zh" to "Chinese")

        /** 用阿里的文字翻译接口。sourceLang 是语言代码，空 = 自动；targetLangName 是英文语言名。 */
        fun dashScope(
            apiKey: String,
            regionIndex: Int,
            sourceLang: String,
            targetLangName: String,
            glossary: Glossary? = null,
            /** 词表按哪种语言取译名（Prefs.LANG_CODES 里的代码）。 */
            glossaryLang: String = "",
            onResult: (String) -> Unit,
        ): LiveTranslator {
            val http = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .callTimeout(5, TimeUnit.SECONDS)
                .build()
            val url = HOSTS[regionIndex.coerceIn(HOSTS.indices)] + "/compatible-mode/v1/chat/completions"
            val source = SOURCE_NAMES[sourceLang] ?: "auto"
            return LiveTranslator(onResult = onResult) { text ->
                val options = JSONObject().put("source_lang", source).put("target_lang", targetLangName)
                val terms = glossary?.matching(text, glossaryLang).orEmpty()
                if (terms.isNotEmpty()) {
                    options.put("terms", JSONArray().apply {
                        terms.forEach { (s, t) -> put(JSONObject().put("source", s).put("target", t)) }
                    })
                }
                val body = JSONObject()
                    .put("model", MODEL)
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", text)))
                    .put("translation_options", options)
                    .toString()
                val request = Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $apiKey")
                    .post(body.toRequestBody(JSON_TYPE))
                    .build()
                http.newCall(request).execute().use { response ->
                    val raw = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        val why = "HTTP ${response.code} ${errorMessage(raw)}".trim()
                        if (response.code in 400..404) throw PermanentError(why)
                        throw java.io.IOException(why)
                    }
                    JSONObject(raw).getJSONArray("choices").getJSONObject(0)
                        .getJSONObject("message").optString("content")
                }
            }
        }

        private fun errorMessage(raw: String): String = try {
            JSONObject(raw).optJSONObject("error")?.optString("message").orEmpty()
        } catch (e: Exception) {
            ""
        }.take(200)
    }
}
