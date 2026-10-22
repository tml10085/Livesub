package app.livesub

import android.os.Handler
import android.os.Looper
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit

/**
 * 用 Gemini 文字模型翻译一小段识别出来的原文。回调都在主线程上执行。
 *
 * 主模型是 gemini-3.5-flash-lite。它繁忙（503 / high demand）、限速（429）、不可用（404、500）
 * 时，自动换下一个同样有免费额度的模型并立即重试；超时则只换模型、不立即重试。
 * 用备用模型 5 分钟后，下一次请求再试回主模型。
 */
class TextTranslator(
    private val apiKey: String,
    private val sourceName: String,
    private val targetName: String,
) {
    interface Callback {
        fun onResult(translation: String)
        fun onError(httpCode: Int, message: String)
        /** 换了翻译模型（在 onResult/onError 之前调用）。 */
        fun onModelSwitched(model: String, reason: String) {}
    }

    @Volatile private var modelIndex = 0
    @Volatile private var switchedAt = 0L
    private var nextRequestId = 0

    private val main = Handler(Looper.getMainLooper())
    // 字幕要求快：一次翻译超过 12 秒就放弃，用更新的内容重试
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()
    @Volatile private var stopped = false

    /**
     * @param context 最近几句已经定稿的 原文→译文，帮助模型理解上下文和人名
     * @param partial 原文是不是还没说完的半句
     * @param draft 同一句话上一次（内容更少时）的译文，用来让新译文尽量少改动、减少字幕闪动
     */
    fun translate(
        text: String,
        context: List<Pair<String, String>>,
        partial: Boolean,
        draft: String,
        callback: Callback,
    ) {
        val system = buildString {
            append("你是视频实时字幕翻译。把用户给出的${sourceName}语音识别文本翻译成${targetName}。")
            append("只输出译文本身，不要解释、不要加引号、不要输出原文。")
            append("识别文本可能有错字或缺少标点，请结合上下文理解，译文要口语、简洁。")
            if (partial) append("这句话还没说完，只翻译已经说出的部分，不要猜测或补全后面的内容。")
            if (draft.isNotEmpty()) {
                append("用户会给出这句话上一版的译文，请在它的基础上更新：已经正确的部分保持原样，只修改需要改的地方，再补上新内容。")
            }
        }
        val user = buildString {
            if (context.isNotEmpty()) {
                append("前文（仅供参考，不要翻译）：\n")
                for ((src, tr) in context) {
                    append("原文：").append(src).append('\n')
                    append("译文：").append(tr).append('\n')
                }
                append('\n')
            }
            if (draft.isNotEmpty()) append("上一版译文：\n").append(draft).append("\n\n")
            append("需要翻译：\n").append(text)
        }
        val body = JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system)))
            )
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", user)))
                )
            )
            .put(
                "generationConfig",
                JSONObject().put("temperature", 0.2).put("maxOutputTokens", 400)
            )
            .toString()

        val id = ++nextRequestId
        LogStore.log(
            "翻译",
            "#$id ${if (partial) "半句" else "整句"} ${text.length}字" +
                (if (draft.isNotEmpty()) "，带上一版译文" else "") +
                "，上下文 ${context.size} 句：${LogStore.clip(text)}"
        )
        attempt(id, body, callback, MODELS.size - 1)
    }

    /** 发一次请求；碰到可换模型解决的错误时，换下一个模型再试（最多把每个模型都试一遍）。 */
    private fun attempt(id: Int, body: String, callback: Callback, retriesLeft: Int) {
        if (stopped) return
        // 用备用模型一段时间后，试回主模型
        if (modelIndex != 0 && System.currentTimeMillis() - switchedAt > BACK_TO_PRIMARY_MS) {
            modelIndex = 0
            LogStore.log("翻译", "备用模型已用 ${BACK_TO_PRIMARY_MS / 60000} 分钟，试回主模型 ${MODELS[0]}")
        }
        val model = MODELS[modelIndex]
        val started = System.currentTimeMillis()
        val request = Request.Builder()
            .url("$BASE_URL/$model:generateContent")
            .header("x-goog-api-key", apiKey)
            .post(body.toRequestBody(JSON))
            .build()

        try {
            http.newCall(request).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: Call, e: IOException) {
                    val ms = System.currentTimeMillis() - started
                    if (e is InterruptedIOException) {
                        LogStore.log("翻译", "#$id $model 超时（$ms 毫秒）")
                        // 超时可能是这个模型太忙：下次换一个，这次不立即重试（字幕那边会用更新的内容再发）
                        switchModel(model, "超时", callback)
                        post { callback.onError(-1, "超时") }
                    } else {
                        LogStore.log("翻译", "#$id $model 网络错误（$ms 毫秒）：${e.javaClass.simpleName}: ${e.message}")
                        post { callback.onError(-1, e.message ?: "网络错误") }
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    val ms = System.currentTimeMillis() - started
                    val code = response.code
                    val raw = response.body?.string().orEmpty()
                    response.close()
                    if (code != 200) {
                        val message = try {
                            JSONObject(raw).optJSONObject("error")?.optString("message")
                        } catch (e: Exception) {
                            null
                        } ?: "HTTP $code"
                        LogStore.log("翻译", "#$id $model 出错 HTTP $code（$ms 毫秒）：${LogStore.clip(raw, 400)}")
                        if (shouldSwitch(code, message) && retriesLeft > 0) {
                            switchModel(model, if (code == 429) "限速" else "繁忙或不可用（HTTP $code）", callback)
                            attempt(id, body, callback, retriesLeft - 1)
                        } else {
                            post { callback.onError(code, message) }
                        }
                        return
                    }
                    val text = parse(raw)
                    if (text == null) {
                        LogStore.log("翻译", "#$id $model 没有返回译文（$ms 毫秒）：${LogStore.clip(raw, 400)}")
                        post { callback.onError(code, "模型没有返回译文") }
                    } else {
                        LogStore.log("翻译", "#$id $model 完成（$ms 毫秒）：${LogStore.clip(text)}")
                        post { callback.onResult(text) }
                    }
                }
            })
        } catch (e: Exception) {
            // 已经停止（线程池已关闭）
        }
    }

    private fun shouldSwitch(code: Int, message: String): Boolean {
        val m = message.lowercase()
        return code == 429 || code == 404 || code == 500 || code == 503 ||
            m.contains("high demand") || m.contains("overloaded") || m.contains("unavailable")
    }

    /** 当前模型出问题时换下一个（多个请求同时失败时只换一次）。 */
    @Synchronized
    private fun switchModel(failedModel: String, reason: String, callback: Callback) {
        if (MODELS[modelIndex] != failedModel) return
        modelIndex = (modelIndex + 1) % MODELS.size
        switchedAt = System.currentTimeMillis()
        val next = MODELS[modelIndex]
        LogStore.log("翻译", "$failedModel $reason，换用 $next")
        post { callback.onModelSwitched(next, reason) }
    }

    /** 取第一个候选里所有非“思考”部分的文字。 */
    private fun parse(raw: String): String? = try {
        val parts = JSONObject(raw)
            .optJSONArray("candidates")?.optJSONObject(0)
            ?.optJSONObject("content")?.optJSONArray("parts")
        val sb = StringBuilder()
        if (parts != null) {
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                if (part.optBoolean("thought")) continue
                sb.append(part.optString("text"))
            }
        }
        sb.toString().trim().ifEmpty { null }
    } catch (e: Exception) {
        null
    }

    private fun post(block: () -> Unit) {
        main.post { if (!stopped) block() }
    }

    fun stop() {
        stopped = true
        http.dispatcher.cancelAll()
        http.dispatcher.executorService.shutdown()
    }

    companion object {
        /** 依次尝试的翻译模型，都有免费额度（见 Gemini API 价格页）。 */
        val MODELS = listOf("gemini-3.5-flash-lite", "gemini-3.1-flash-lite", "gemini-2.5-flash-lite")
        private const val BACK_TO_PRIMARY_MS = 5 * 60 * 1000L
        private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"
        private val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
