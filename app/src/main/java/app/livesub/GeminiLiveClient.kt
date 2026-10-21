package app.livesub

import android.os.SystemClock
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 连接 Gemini Live Translate（gemini-3.5-live-translate-preview）。
 * 输入：16 kHz 单声道 16-bit PCM，每块 100 ms。
 * 输出：读取 inputTranscription（原文）和 outputTranscription（译文）的文字，译音丢弃不播放。
 *
 * 一个连接大约 10 分钟会被服务器关闭，所以这里在收到 goAway 或连了 9 分钟时主动换新连接。
 */
class GeminiLiveClient(
    private val apiKey: String,
    private val targetLang: String,
    private val listener: Listener,
) {
    interface Listener {
        fun onStatus(text: String)
        fun onInput(text: String)
        fun onOutput(text: String)
        fun onTurnComplete()
        fun onFatal(message: String)
    }

    private val http = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()

    @Volatile private var ws: WebSocket? = null
    @Volatile private var ready = false
    @Volatile private var stopped = false
    @Volatile private var connectedAt = 0L
    @Volatile private var generation = 0
    @Volatile private var failures = 0

    fun start() {
        stopped = false
        connect()
    }

    @Synchronized
    private fun connect() {
        if (stopped) return
        ready = false
        connectedAt = 0L
        val myGen = ++generation
        val request = Request.Builder().url(WS_URL + apiKey).build()
        ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (myGen != generation) return
                webSocket.send(setupMessage())
                listener.onStatus("已连接，正在初始化…")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (myGen == generation) handle(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (myGen == generation) handle(bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                onDisconnected(myGen, code, reason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val reason = response?.message?.takeIf { it.isNotBlank() }
                    ?: t.message ?: t.javaClass.simpleName
                onDisconnected(myGen, response?.code ?: -1, reason)
            }
        })
    }

    private fun setupMessage(): String {
        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
            .put(
                "translationConfig",
                JSONObject()
                    .put("targetLanguageCode", targetLang)
                    .put("echoTargetLanguage", false)
            )
        val setup = JSONObject()
            .put("model", "models/$MODEL")
            .put("generationConfig", generationConfig)
        return JSONObject().put("setup", setup).toString()
    }

    private fun handle(raw: String) {
        val msg = try {
            JSONObject(raw)
        } catch (e: Exception) {
            return
        }
        if (msg.has("setupComplete")) {
            ready = true
            connectedAt = SystemClock.elapsedRealtime()
            listener.onStatus("● 正在聆听（自动识别语言）")
        }
        msg.optJSONObject("serverContent")?.let { content ->
            content.optJSONObject("inputTranscription")?.optString("text")
                ?.takeIf { it.isNotEmpty() }?.let { listener.onInput(it) }
            content.optJSONObject("outputTranscription")?.optString("text")
                ?.takeIf { it.isNotEmpty() }?.let { listener.onOutput(it) }
            if (content.optBoolean("turnComplete")) listener.onTurnComplete()
        }
        if (msg.has("goAway")) rotate()
        msg.optJSONObject("error")?.let { listener.onStatus("服务器提示：" + it.optString("message")) }
    }

    /** 由录音线程调用，pcm 为 100 ms 的 16 kHz 单声道小端 PCM。 */
    fun sendAudio(pcm: ByteArray) {
        val socket = ws ?: return
        if (!ready || stopped) return
        if (SystemClock.elapsedRealtime() - connectedAt > ROTATE_AFTER_MS) {
            rotate()
            return
        }
        val b64 = Base64.encodeToString(pcm, Base64.NO_WRAP)
        socket.send("{\"realtimeInput\":{\"audio\":{\"data\":\"$b64\",\"mimeType\":\"audio/pcm;rate=16000\"}}}")
    }

    /** 开一个新连接替换旧连接（旧连接的回调会因为 generation 变化被忽略）。 */
    @Synchronized
    private fun rotate() {
        if (stopped) return
        val old = ws
        failures = 0
        connect()
        old?.close(1000, "rotate")
    }

    @Synchronized
    private fun onDisconnected(gen: Int, code: Int, reason: String) {
        if (gen != generation || stopped) return
        generation++
        ready = false
        val lived = if (connectedAt > 0) SystemClock.elapsedRealtime() - connectedAt else 0L
        failures = if (lived > 30_000) 0 else failures + 1
        val why = reason.ifBlank { "code $code" }
        if (isFatal(code, why) || failures >= MAX_FAILURES) {
            stopped = true
            listener.onFatal("Gemini 连接失败：$why")
            return
        }
        listener.onStatus("重新连接中…（$why）")
        val delay = if (failures <= 1) 500L else minOf(15_000L, 1000L shl failures)
        try {
            scheduler.schedule(Runnable { connect() }, delay, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            // 已经停止
        }
    }

    private fun isFatal(code: Int, reason: String): Boolean {
        val r = reason.lowercase()
        return code == 400 || code == 401 || code == 403 || code == 404 ||
            r.contains("api key") || r.contains("api_key") || r.contains("permission") ||
            r.contains("not found") || r.contains("not supported") || r.contains("quota")
    }

    fun stop() {
        stopped = true
        synchronized(this) { generation++ }
        ws?.close(1000, "stop")
        ws = null
        scheduler.shutdownNow()
        http.dispatcher.executorService.shutdown()
    }

    companion object {
        const val MODEL = "gemini-3.5-live-translate-preview"
        private const val WS_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key="
        private const val ROTATE_AFTER_MS = 9 * 60 * 1000L
        private const val MAX_FAILURES = 6
    }
}
