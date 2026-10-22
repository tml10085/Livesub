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
 * 连接 Gemini Live API，两种用法：
 * - TRANSLATE：gemini-3.5-live-translate-preview 同声传译。读取原文（inputTranscription）
 *   和译文（outputTranscription）的文字，译音丢弃不播放。
 * - TRANSCRIBE：gemini-3.5-transcribe-live 实时语音识别。读取临时结果
 *   （interimInputTranscription）和定稿结果（inputTranscription）。
 * 输入都是 16 kHz 单声道 16-bit PCM，每块 100 ms。
 *
 * 一个连接大约 10 分钟会被服务器关闭，所以在收到 goAway 或连了 9 分钟时换新连接。
 * 换连接时旧连接再保留几秒，让它把最后一句的结果发完。
 */
class GeminiLiveClient(
    private val apiKey: String,
    private val kind: Kind,
    /** TRANSLATE：目标语言代码；TRANSCRIBE：识别语言代码，空字符串表示自动识别。 */
    private val langCode: String,
    private val listener: Listener,
) {
    enum class Kind { TRANSLATE, TRANSCRIBE }

    interface Listener {
        fun onStatus(text: String)
        fun onInput(text: String)
        fun onInterim(text: String) {}
        fun onOutput(text: String) {}
        fun onTurnComplete() {}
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
    /** 正在退役的旧连接：不再发音频，但还接收它的译文。 */
    @Volatile private var retiringGeneration = -1
    @Volatile private var retiringWs: WebSocket? = null
    @Volatile private var failures = 0

    /**
     * 设置消息的写法，服务器拒绝时换另一种再试一次：
     * - TRANSLATE：官方 API 参考把转写开关放在 setup 顶层（0）；翻译文档示例放在 generationConfig 里（1）。
     * - TRANSCRIBE：带缩短断句停顿的 realtimeInputConfig（0）；不带（1），以防该模型不接受这个参数。
     */
    @Volatile private var setupLayout = 0
    private var triedOtherLayout = false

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
        log("连接 #$myGen 开始（模型 ${if (kind == Kind.TRANSCRIBE) TRANSCRIBE_MODEL else MODEL}，设置写法 $setupLayout）")
        val request = Request.Builder().url(WS_URL + apiKey).build()
        ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (myGen != generation) return
                val setup = setupMessage()
                log("连接 #$myGen 已打开，发送设置：$setup")
                webSocket.send(setup)
                listener.onStatus("已连接，正在初始化…")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handle(myGen, text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handle(myGen, bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                log("连接 #$myGen 被服务器关闭：code=$code reason=$reason")
                webSocket.close(1000, null)
                onDisconnected(myGen, code, reason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val reason = response?.message?.takeIf { it.isNotBlank() }
                    ?: t.message ?: t.javaClass.simpleName
                log("连接 #$myGen 失败：${t.javaClass.simpleName}: ${t.message} · HTTP ${response?.code}")
                onDisconnected(myGen, response?.code ?: -1, reason)
            }
        })
        // 15 秒还没完成初始化，就当作这次连接失败
        schedule(SETUP_TIMEOUT_MS) {
            if (myGen == generation && !ready && !stopped) {
                log("连接 #$myGen 初始化超时（${SETUP_TIMEOUT_MS / 1000} 秒没收到 setupComplete）")
                ws?.cancel()
                onDisconnected(myGen, -1, "初始化超时")
            }
        }
    }

    private fun setupMessage(): String {
        if (kind == Kind.TRANSCRIBE) {
            val languages = JSONArray()
            if (langCode.isNotEmpty()) languages.put(langCode)
            val setup = JSONObject()
                .put("model", "models/$TRANSCRIBE_MODEL")
                .put(
                    "generationConfig",
                    JSONObject().put("responseModalities", JSONArray().put("TEXT"))
                )
                .put("inputAudioTranscription", JSONObject().put("languageCodes", languages))
            if (setupLayout == 0) {
                // 停顿 300 毫秒就算一句话说完：AI 配音这类几乎不停顿的语音也能断句
                setup.put(
                    "realtimeInputConfig",
                    JSONObject().put(
                        "automaticActivityDetection",
                        JSONObject()
                            .put("silenceDurationMs", VAD_SILENCE_MS)
                            .put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH")
                    )
                )
            }
            return JSONObject().put("setup", setup).toString()
        }
        val translation = JSONObject()
            .put("targetLanguageCode", langCode)
            .put("echoTargetLanguage", false)
        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put("translationConfig", translation)
        val setup = JSONObject()
            .put("model", "models/$MODEL")
            .put("generationConfig", generationConfig)
        if (setupLayout == 0) {
            setup.put("inputAudioTranscription", JSONObject())
            setup.put("outputAudioTranscription", JSONObject())
        } else {
            generationConfig.put("inputAudioTranscription", JSONObject())
            generationConfig.put("outputAudioTranscription", JSONObject())
        }
        return JSONObject().put("setup", setup).toString()
    }

    private fun handle(gen: Int, raw: String) {
        val isCurrent = gen == generation
        val isRetiring = gen == retiringGeneration
        if (!isCurrent && !isRetiring) return
        val msg = try {
            JSONObject(raw)
        } catch (e: Exception) {
            return
        }
        val tag = if (isCurrent) "#$gen" else "#$gen(旧)"
        // 记录服务器发来的、不是普通内容的消息（音频除外），方便排查
        val keys = msg.keys().asSequence().filter { it != "serverContent" && it != "usageMetadata" }.toList()
        if (keys.isNotEmpty()) log("$tag 收到 ${keys.joinToString()}：${LogStore.clip(raw, 300)}")

        // 文字：当前连接和正在退役的连接都接收
        msg.optJSONObject("serverContent")?.let { content ->
            // 临时结果只看当前连接，避免新旧连接的半句互相覆盖
            if (isCurrent) {
                content.optJSONObject("interimInputTranscription")?.optString("text")?.let {
                    log("$tag 临时：${LogStore.clip(it, 120)}")
                    listener.onInterim(it)
                }
            }
            content.optJSONObject("inputTranscription")?.optString("text")
                ?.takeIf { it.isNotEmpty() }?.let {
                    log("$tag 原文定稿：${LogStore.clip(it)}")
                    listener.onInput(it)
                }
            content.optJSONObject("outputTranscription")?.optString("text")
                ?.takeIf { it.isNotEmpty() }?.let {
                    log("$tag 译文片段：${LogStore.clip(it)}")
                    listener.onOutput(it)
                }
            if (content.optBoolean("turnComplete")) {
                log("$tag turnComplete")
                listener.onTurnComplete()
            }
        }
        if (!isCurrent) return
        if (msg.has("setupComplete")) {
            ready = true
            failures = 0
            connectedAt = SystemClock.elapsedRealtime()
            listener.onStatus(
                if (kind == Kind.TRANSCRIBE) "● 快速模式 · 正在聆听" else "● 正在聆听（自动识别语言）"
            )
        }
        if (msg.has("goAway")) rotate()
        msg.optJSONObject("error")?.let {
            listener.onStatus("服务器提示：" + it.optString("message"))
        }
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

    /**
     * 让识别模型立即把正在说的内容定稿（官方文档里的“混合 VAD”用法）。
     * 之后继续发送的音频会自动重新打开音频流。
     */
    fun forceEndOfSpeech() {
        val socket = ws ?: return
        if (!ready || stopped) return
        log("连续说话太久，发送 audioStreamEnd 强制定稿")
        socket.send(AUDIO_STREAM_END)
    }

    private fun log(message: String) {
        LogStore.log(if (kind == Kind.TRANSCRIBE) "识别" else "同传", message)
    }

    /** 开新连接；旧连接停止发音频，保留几秒把剩下的译文收完再关。 */
    @Synchronized
    private fun rotate() {
        if (stopped || !ready) return
        log("换新连接（连接时长到期或收到 goAway），旧连接 #$generation 保留 ${RETIRE_GRACE_MS / 1000} 秒")
        val old = ws
        // 告诉旧连接音频结束，让它把正在说的半句定稿发回来
        old?.send(AUDIO_STREAM_END)
        retiringWs?.close(1000, "rotate")
        retiringWs = old
        retiringGeneration = generation
        connect()
        schedule(RETIRE_GRACE_MS) {
            old?.close(1000, "rotate")
            if (retiringWs === old) retiringWs = null
        }
    }

    @Synchronized
    private fun onDisconnected(gen: Int, code: Int, reason: String) {
        if (gen != generation || stopped) return
        val wasReady = ready
        generation++
        ready = false
        val why = reason.ifBlank { "code $code" }

        // 还没初始化成功就被拒绝：可能是设置消息格式不对，换另一种写法试一次
        if (!wasReady && !triedOtherLayout && looksLikeBadSetup(why)) {
            triedOtherLayout = true
            setupLayout = 1 - setupLayout
            log("设置被拒绝（$why），换设置写法 $setupLayout 重试")
            listener.onStatus("换一种设置格式重试…")
            schedule(300) { connect() }
            return
        }

        val lived = if (connectedAt > 0) SystemClock.elapsedRealtime() - connectedAt else 0L
        failures = if (lived > 30_000) 0 else failures + 1
        if (isFatal(code, why) || failures >= MAX_FAILURES) {
            stopped = true
            log("放弃重连（连续失败 $failures 次，code=$code，$why）")
            listener.onFatal("Gemini 连接失败：$why")
            return
        }
        listener.onStatus("重新连接中…（$why）")
        val delay = if (failures <= 1) 500L else minOf(15_000L, 1000L shl failures)
        log("断开（code=$code，$why），$delay 毫秒后重连，连续失败 $failures 次")
        schedule(delay) { connect() }
    }

    private fun looksLikeBadSetup(reason: String): Boolean {
        val r = reason.lowercase()
        return r.contains("unknown name") || r.contains("invalid json") ||
            r.contains("cannot find field") || r.contains("invalid argument")
    }

    private fun isFatal(code: Int, reason: String): Boolean {
        val r = reason.lowercase()
        return code == 400 || code == 401 || code == 403 || code == 404 ||
            r.contains("api key") || r.contains("api_key") || r.contains("permission") ||
            r.contains("not found") || r.contains("not supported") ||
            r.contains("unknown name") || r.contains("invalid json")
    }

    private fun schedule(delayMs: Long, block: () -> Unit) {
        try {
            scheduler.schedule(Runnable { block() }, delayMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            // 已经停止
        }
    }

    fun stop() {
        stopped = true
        synchronized(this) {
            generation++
            retiringGeneration = -1
        }
        ws?.close(1000, "stop")
        ws = null
        retiringWs?.close(1000, "stop")
        retiringWs = null
        scheduler.shutdownNow()
        http.dispatcher.executorService.shutdown()
    }

    companion object {
        const val MODEL = "gemini-3.5-live-translate-preview"
        const val TRANSCRIBE_MODEL = "gemini-3.5-transcribe-live"
        private const val WS_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key="
        private const val ROTATE_AFTER_MS = 9 * 60 * 1000L
        private const val RETIRE_GRACE_MS = 4000L
        private const val SETUP_TIMEOUT_MS = 15_000L
        private const val MAX_FAILURES = 6
        private const val VAD_SILENCE_MS = 300
        private const val AUDIO_STREAM_END = "{\"realtimeInput\":{\"audioStreamEnd\":true}}"
    }
}
