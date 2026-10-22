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
 * 用 Gemini 文字模型（gemini-3.5-flash-lite）翻译一小段识别出来的原文。
 * 回调都在主线程上执行。
 */
class TextTranslator(
    private val apiKey: String,
    private val sourceName: String,
    private val targetName: String,
) {
    interface Callback {
        fun onResult(translation: String)
        fun onError(httpCode: Int, message: String)
    }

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

        val request = Request.Builder()
            .url("$BASE_URL/$MODEL:generateContent")
            .header("x-goog-api-key", apiKey)
            .post(body.toString().toRequestBody(JSON))
            .build()

        http.newCall(request).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: Call, e: IOException) {
                val message = if (e is InterruptedIOException) "超时" else e.message ?: "网络错误"
                post { callback.onError(-1, message) }
            }

            override fun onResponse(call: Call, response: Response) {
                val code = response.code
                val raw = response.body?.string().orEmpty()
                response.close()
                if (code != 200) {
                    val message = try {
                        JSONObject(raw).optJSONObject("error")?.optString("message")
                    } catch (e: Exception) {
                        null
                    } ?: "HTTP $code"
                    post { callback.onError(code, message) }
                    return
                }
                val text = parse(raw)
                if (text == null) {
                    post { callback.onError(code, "模型没有返回译文") }
                } else {
                    post { callback.onResult(text) }
                }
            }
        })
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
        const val MODEL = "gemini-3.5-flash-lite"
        private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"
        private val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
