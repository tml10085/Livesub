package app.livesub

import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * 快速字幕的翻译：按“段落”滚动翻译。
 *
 * 识别那边停顿 0.4 秒就算一句结束，常把一句话切成好几段（“아주.”“재밌게.”“잘 만들어가고 있습니다.”），
 * 一段一段单独翻译会很生硬。所以：
 * - 中间停顿不长的几段算同一段落；每多一段（或说话中每隔一小会儿），把整段重新翻译一遍、原地替换，
 *   字幕先出个大概，再越来越通顺（边出边改）。
 * - 停顿超过约 1.8 秒，或这一段已经够长并且说完了一句，就定稿：译文挪到上一行，开始新的段落。
 * - 翻译时带上前几段的原文和译文，让人名、指代、话题前后连贯。
 *
 * 线程：所有入口都加锁，可以在任意线程调用。
 */
class ParagraphTranslator(
    private val backend: TranslateBackend,
    private val out: Output,
    private val log: (String) -> Unit,
    private val now: () -> Long,
    private val schedule: (Long, () -> Unit) -> Unit,
) {
    interface Output {
        /** 当前段落的译文（会被后面的版本替换）。 */
        fun preview(text: String)
        /** 段落定稿。 */
        fun commit(text: String)
        fun status(text: String)
        /** 重试也没用的错误（Key 无效、欠费等），应停止。 */
        fun fatal(code: Int, why: String)
    }

    private class Closing(val source: String, var draft: String, var draftFor: String, var retries: Int = 0)

    private val lock = Any()
    private val segments = ArrayList<String>()
    private var partial = ""
    /** 当前段落最近一次显示的译文，以及它对应的原文。 */
    private var shown = ""
    private var shownFor = ""
    private var closing: Closing? = null
    private val history = ArrayDeque<Pair<String, String>>()

    private var inFlight: TranslateRequest? = null
    private var cancelInFlight: (() -> Unit)? = null
    private var nextId = 0
    private var lastPartialAt = 0L
    private var partialInterval = PARTIAL_INTERVAL_MS
    private var pumpScheduled = false
    private var closeToken = 0
    @Volatile private var stopped = false

    /** 识别出一段说完的话。 */
    fun onSegment(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        synchronized(lock) {
            if (stopped) return
            segments.add(t)
            partial = ""
            // 半句翻译还在路上：段落已经变了，它的结果没用了，取消掉让整段马上翻译
            if (inFlight?.unfinished == true) cancelInFlight?.invoke()
            val length = paragraphSource().length
            if (length >= MAX_PARAGRAPH_CHARS || (length >= MIN_CLOSE_CHARS && t.last() in SENTENCE_ENDS)) {
                startClose()
            } else {
                scheduleClose()
            }
            pump()
        }
    }

    /** 正在说、还没说完的部分（会变）。 */
    fun onPartial(text: String) {
        synchronized(lock) {
            if (stopped) return
            partial = text.trim()
            // 还在说：这一段先不定稿
            if (partial.isNotEmpty()) closeToken++ else if (segments.isNotEmpty()) scheduleClose()
            pump()
        }
    }

    fun stop() {
        synchronized(lock) {
            stopped = true
            cancelInFlight?.invoke()
        }
    }

    private fun paragraphSource(): String = segments.joinToString(" ")

    private fun scheduleClose() {
        val token = ++closeToken
        schedule(PARAGRAPH_GAP_MS) {
            synchronized(lock) {
                if (stopped || token != closeToken || partial.isNotEmpty()) return@synchronized
                startClose()
                pump()
            }
        }
    }

    /** 当前段落定稿：内容固定下来等最终译文，之后的话进新段落。 */
    private fun startClose() {
        if (segments.isEmpty()) return
        closeToken++
        val source = paragraphSource()
        val prev = closing
        if (prev != null) {
            // 上一段还没翻译完又要定稿新的一段：合并成一段一起定稿，不让字幕越积越多
            closing = Closing("${prev.source} $source", prev.draft, "")
        } else {
            closing = Closing(source, shown, shownFor)
        }
        segments.clear()
        shown = ""
        shownFor = ""
    }

    private fun pump() {
        if (stopped || inFlight != null) return
        val c = closing
        if (c != null) {
            if (c.draftFor == c.source && c.draft.isNotEmpty()) {
                // 这段原文刚翻译过，直接用那版定稿，不用再发请求
                commit(c, c.draft)
                pump()
                return
            }
            send(TranslateRequest(++nextId, c.source, unfinished = false, draft = c.draft, context = history.toList()))
            return
        }
        val parts = ArrayList(segments)
        if (partial.isNotEmpty()) parts.add(partial)
        val source = parts.joinToString(" ")
        if (source.isEmpty() || source == shownFor) return
        val unfinished = partial.isNotEmpty()
        if (unfinished) {
            if (segments.isEmpty() && partial.length < MIN_PARTIAL_CHARS) return
            val wait = lastPartialAt + partialInterval - now()
            if (wait > 0) {
                if (!pumpScheduled) {
                    pumpScheduled = true
                    schedule(wait) {
                        synchronized(lock) {
                            pumpScheduled = false
                            pump()
                        }
                    }
                }
                return
            }
            lastPartialAt = now()
        }
        send(TranslateRequest(++nextId, source.takeLast(MAX_SOURCE_CHARS), unfinished, shown, history.toList()))
    }

    private fun send(req: TranslateRequest) {
        inFlight = req
        cancelInFlight = backend.translate(req) { result -> onResult(req, result) }
    }

    private fun onResult(req: TranslateRequest, result: TranslateResult) {
        synchronized(lock) {
            if (inFlight !== req) return
            inFlight = null
            cancelInFlight = null
            if (stopped) return
            when (result) {
                is TranslateResult.Ok -> onTranslated(req, result)
                is TranslateResult.Fail -> onFailed(req, result)
            }
            pump()
        }
    }

    private fun onTranslated(req: TranslateRequest, result: TranslateResult.Ok) {
        if (partialInterval > PARTIAL_INTERVAL_MS) partialInterval -= 100
        val text = result.text
        val c = closing
        val kind = when {
            c != null && req.source == c.source && !req.unfinished -> "定稿"
            req.unfinished -> "半句"
            else -> "整段"
        }
        log("译文 #${req.id}（$kind，${result.model}，${result.ms} 毫秒）：${LogStore.clip(text)}")
        if (c != null) {
            if (req.source == c.source && !req.unfinished) {
                commit(c, text)
            } else if (text.isNotEmpty() && c.source.startsWith(req.source)) {
                // 定稿前发出的较早版本：留作参考，不显示
                c.draft = text
            }
            return
        }
        if (text.isEmpty()) return
        // 段落在请求期间又变长了也照样显示：这是目前最新的译文，下一版很快就到
        shown = text
        shownFor = req.source
        out.preview(text)
    }

    private fun onFailed(req: TranslateRequest, result: TranslateResult.Fail) {
        if (result.canceled) return
        log("翻译 #${req.id} 失败（HTTP ${result.code}，${result.ms} 毫秒）：${result.why}")
        if (result.fatal) {
            stopped = true
            out.fatal(result.code, result.why)
            return
        }
        if (result.code == 429) partialInterval = minOf(5000L, partialInterval * 2)
        val c = closing ?: return
        if (req.source != c.source) return
        if (c.retries < CLOSE_RETRIES) {
            c.retries++
            return // pump() 会重发定稿请求
        }
        // 实在翻不出来：有草稿就用草稿定稿，没有就跳过（原文还在字幕上）
        out.status("有一段翻译失败（${result.why}）")
        commit(c, c.draft)
    }

    private fun commit(c: Closing, text: String) {
        closing = null
        if (text.isNotEmpty()) {
            history.addLast(c.source to text)
            while (history.size > CONTEXT_PARAGRAPHS) history.removeFirst()
        }
        out.commit(text)
    }

    companion object {
        /** 停顿这么久没再说话，这一段就定稿。 */
        const val PARAGRAPH_GAP_MS = 1800L
        /** 段落至少这么长、并且以句末标点结束，就马上定稿。 */
        const val MIN_CLOSE_CHARS = 20
        /** 段落太长就定稿，免得字幕一大段。 */
        const val MAX_PARAGRAPH_CHARS = 70
        const val MIN_PARTIAL_CHARS = 4
        const val MAX_SOURCE_CHARS = 200
        const val PARTIAL_INTERVAL_MS = 800L
        const val CLOSE_RETRIES = 2
        const val CONTEXT_PARAGRAPHS = 3
        private val SENTENCE_ENDS = setOf('.', '?', '!', '。', '？', '！', '…')
    }
}

/** 一次翻译请求。 */
class TranslateRequest(
    val id: Int,
    val source: String,
    /** 最后一部分还没说完。 */
    val unfinished: Boolean,
    /** 这一段上一版的译文（让新译文尽量少改动，减少字幕闪动）。 */
    val draft: String,
    /** 前几段的原文和译文。 */
    val context: List<Pair<String, String>>,
)

sealed class TranslateResult {
    class Ok(val text: String, val model: String, val ms: Long) : TranslateResult()
    class Fail(
        val code: Int,
        val why: String,
        val ms: Long,
        val fatal: Boolean = false,
        val canceled: Boolean = false,
    ) : TranslateResult()
}

interface TranslateBackend {
    /** 发出翻译请求，完成后调用 done（在别的线程）。返回取消函数。 */
    fun translate(req: TranslateRequest, done: (TranslateResult) -> Unit): () -> Unit
}

/**
 * 用阿里云百炼翻译：优先用通用文字模型（能带上下文），模型不可用时依次换下一个，
 * 都不行就退回专用翻译模型 qwen-mt-flash（不带上下文）。
 */
class DashScopeTranslateBackend(
    private val http: OkHttpClient,
    private val apiKey: String,
    /** 例如 https://dashscope.aliyuncs.com */
    private val baseUrl: String,
    /** 源语言的中文名，例如“韩语”；空字符串表示自动识别。 */
    private val sourceLabel: String,
    /** 目标语言的中文名，例如“简体中文”。 */
    private val targetLabel: String,
    /** qwen-mt 用的目标语言英文名，例如 Chinese。 */
    private val targetMtName: String,
    private val log: (String) -> Unit,
    private val now: () -> Long,
) : TranslateBackend {
    @Volatile private var modelIndex = 0

    override fun translate(req: TranslateRequest, done: (TranslateResult) -> Unit): () -> Unit {
        val started = now()
        var call: Call? = null
        var canceled = false
        fun attempt() {
            val model = MODELS[modelIndex]
            val body = if (model == MT_MODEL) mtBody(req) else chatBody(model, req)
            val request = Request.Builder()
                .url("$baseUrl/compatible-mode/v1/chat/completions")
                .header("Authorization", "Bearer $apiKey")
                .post(body.toRequestBody(JSON_TYPE))
                .build()
            val c = http.newCall(request)
            call = c
            c.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    val why = e.message ?: e.javaClass.simpleName
                    done(
                        TranslateResult.Fail(
                            -1, why, now() - started,
                            fatal = TlsCheck.isCertError(e), canceled = canceled || call.isCanceled(),
                        )
                    )
                }

                override fun onResponse(call: Call, response: Response) {
                    val raw = try {
                        response.use { it.body?.string().orEmpty() }
                    } catch (e: Exception) {
                        ""
                    }
                    if (!response.isSuccessful) {
                        val why = errorMessage(raw) ?: "HTTP ${response.code}"
                        // 这个模型用不了：换下一个再试
                        if (modelUnavailable(response.code, why) && modelIndex < MODELS.size - 1) {
                            modelIndex++
                            log("翻译模型 $model 不可用（$why），改用 ${MODELS[modelIndex]}")
                            if (!canceled) attempt()
                            return
                        }
                        done(TranslateResult.Fail(response.code, why, now() - started, fatal = isFatal(response.code, why)))
                        return
                    }
                    val text = try {
                        JSONObject(raw).getJSONArray("choices").getJSONObject(0)
                            .getJSONObject("message").optString("content")
                    } catch (e: Exception) {
                        ""
                    }
                    done(TranslateResult.Ok(clean(text), model, now() - started))
                }
            })
        }
        attempt()
        return {
            canceled = true
            call?.cancel()
        }
    }

    private fun chatBody(model: String, req: TranslateRequest): String {
        val from = sourceLabel.ifEmpty { "外语" }
        val system = buildString {
            append("你是直播实时字幕的翻译。把用户给出的${from}语音识别文本翻译成${targetLabel}。")
            append("只输出译文，不要解释，不要加引号，不要输出原文。")
            append("识别文本来自口语，可能有错字、重复或断句不准，请结合前文理解后，译成通顺自然的${targetLabel}口语；")
            append("人名和专有名词前后保持一致。")
            if (req.unfinished) append("这段话还没说完：只翻译已经说出的部分，不要猜测或补全后面的内容。")
            if (req.draft.isNotEmpty()) {
                append("用户会给出这段话上一版的译文：在它的基础上更新，已经合适的部分尽量保持原样，只改需要改的地方，再接上新内容。")
            }
        }
        val user = buildString {
            if (req.context.isNotEmpty()) {
                append("前文（仅供参考，不要翻译）：\n")
                for ((src, tr) in req.context) {
                    append("原文：").append(src).append('\n')
                    append("译文：").append(tr).append('\n')
                }
                append('\n')
            }
            if (req.draft.isNotEmpty()) append("上一版译文：\n").append(req.draft).append("\n\n")
            append("需要翻译：\n").append(req.source)
        }
        return JSONObject()
            .put("model", model)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", user))
            )
            // 字幕要快：不开深度思考
            .put("enable_thinking", false)
            .put("temperature", 0.3)
            .put("max_tokens", 400)
            .toString()
    }

    private fun mtBody(req: TranslateRequest): String = JSONObject()
        .put("model", MT_MODEL)
        .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", req.source)))
        .put("translation_options", JSONObject().put("source_lang", "auto").put("target_lang", targetMtName))
        .toString()

    /** 去掉模型偶尔加上的引号、“译文：”前缀（两者可能嵌套，反复去到不变为止）。 */
    private fun clean(text: String): String {
        var t = text.trim()
        while (true) {
            val before = t
            for (prefix in listOf("译文：", "译文:", "翻译：", "翻译:")) {
                if (t.startsWith(prefix)) t = t.substring(prefix.length).trim()
            }
            if (t.length >= 2 && t.first() in "\"“「" && t.last() in "\"”」") t = t.substring(1, t.length - 1).trim()
            if (t == before) return t
        }
    }

    private fun errorMessage(body: String): String? = try {
        val json = JSONObject(body)
        val err = json.optJSONObject("error")
        listOf(
            err?.optString("code") ?: json.optString("code"),
            err?.optString("message") ?: json.optString("message"),
        ).filter { it.isNotBlank() }.joinToString("：").ifBlank { null }
    } catch (e: Exception) {
        body.trim().takeIf { it.isNotEmpty() }?.take(200)
    }

    private fun modelUnavailable(code: Int, why: String): Boolean {
        val r = why.lowercase()
        return code == 404 || r.contains("model_not_found") || r.contains("modelnotfound") ||
            r.contains("model not found") || r.contains("not exist") || r.contains("not supported") ||
            r.contains("accessdenied") || r.contains("access denied") ||
            (code == 400 && (r.contains("model") || r.contains("enable_thinking")))
    }

    private fun isFatal(code: Int, why: String): Boolean {
        val r = why.lowercase()
        return code == 401 || TlsCheck.isCertError(why) || r.contains("invalidapikey") ||
            r.contains("invalid_api_key") || r.contains("arrearage") ||
            ((code == 403 || code == 404) && modelIndex == MODELS.size - 1)
    }

    companion object {
        const val MT_MODEL = "qwen-mt-flash"
        /** 依次尝试：最新的快速通用模型 → 通用别名 → 专用翻译模型。 */
        val MODELS = listOf("qwen3.8-flash", "qwen-flash", MT_MODEL)
        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
