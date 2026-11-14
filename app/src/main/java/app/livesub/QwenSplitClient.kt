package app.livesub

import android.os.SystemClock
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
 * 快速字幕：识别和翻译分开做，都用阿里云百炼（和通义千问同一个 Key）。
 *
 * 1. 实时语音识别 qwen3-asr-flash-realtime（WebSocket）：边说边返回原文。
 *    每条 …transcription.text 事件里，text 是这段话已确认的部分，stash 是还会变的部分，
 *    两者都是“到目前为止的全部”，不是新增片段；…transcription.completed 给出整段定稿。
 * 2. 翻译交给 ParagraphTranslator：按段落滚动翻译、带上下文（详见那个类）。
 *    优先用通用文字模型 qwen3.8-flash，不可用时依次换 qwen-flash、qwen-mt-flash。
 *
 * 文档：help.aliyun.com/zh/model-studio/qwen-real-time-speech-recognition、
 * help.aliyun.com/zh/model-studio/machine-translation
 */
class QwenSplitClient(
    private val apiKey: String,
    /** 0 = 北京，1 = 新加坡。 */
    private val regionIndex: Int,
    /** 识别用的源语言代码（ko、ja、en、zh…），空字符串 = 自动识别。 */
    private val sourceLang: String,
    /** 源语言的中文名（写进翻译提示），空字符串 = 自动识别。 */
    private val sourceLabel: String,
    /** 目标语言名，例如“简体中文”。 */
    private val targetLabel: String,
    /** 专用翻译模型用的目标语言英文名，例如 Chinese。 */
    private val targetLangName: String,
    private val listener: Translator.Listener,
) : Translator {

    /** 声音上传：断线暂存补发、排队控制、Opus / PCM 自动选择。 */
    private val audio = AliAudioSender(::log)

    // 不用 WebSocket 心跳：上传堵住时心跳排在声音后面发不出去，会把还能用的连接掐断。
    // 连接发不发得动由 AudioUplink 根据排队情况判断。
    private val http = OkHttpClient.Builder()
        .socketFactory(audio.socketFactory())
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val translateHttp = http.newBuilder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()

    /** 按段落滚动翻译、带上下文。 */
    private val paragraphs = ParagraphTranslator(
        DashScopeTranslateBackend(
            translateHttp, apiKey, HTTP_HOSTS[regionIndex.coerceIn(HTTP_HOSTS.indices)],
            sourceLabel, targetLabel, targetLangName, ::log,
        ) { SystemClock.elapsedRealtime() },
        object : ParagraphTranslator.Output {
            override fun preview(text: String) = listener.onOutputPreview(text)

            override fun commit(text: String) {
                listener.onOutputPreview("")
                if (text.isNotEmpty()) listener.onOutput(text)
                listener.onTurnComplete()
            }

            override fun status(text: String) = listener.onStatus(text)

            override fun fatal(code: Int, why: String) {
                synchronized(this@QwenSplitClient) {
                    if (stopped) return
                    stopped = true
                    generation++
                }
                ws?.closeThenCancel("fatal")
                listener.onFatal(friendlyError(code, "翻译：$why"))
            }
        },
        ::log,
        { SystemClock.elapsedRealtime() },
        { delay, block -> schedule(delay, block) },
    )
    /** 正在因为改上传格式而重连，这次断开不算失败。 */
    @Volatile private var retryingFormat = false
    /** 因为上传太慢主动换连接，这次断开不算失败。 */
    @Volatile private var uplinkReconnect = false

    @Volatile private var ws: WebSocket? = null
    @Volatile private var ready = false
    @Volatile private var stopped = false
    @Volatile private var generation = 0
    @Volatile private var connectedAt = 0L
    @Volatile private var failures = 0
    @Volatile private var lastError: String? = null

    // ---- 识别：当前这段话（只在 WebSocket 读线程上访问）----
    private var curItem = ""
    /** 当前这段话里已经切出去翻译的开头部分。 */
    private var consumed = ""

    override fun start() {
        stopped = false
        connect()
    }

    // ================= 识别连接 =================

    @Synchronized
    private fun connect() {
        if (stopped) return
        ready = false
        connectedAt = 0L
        lastError = null
        val myGen = ++generation
        val url = WS_HOSTS[regionIndex.coerceIn(WS_HOSTS.indices)] + "/api-ws/v1/realtime?model=" + ASR_MODEL
        log("识别连接 #$myGen 开始（$url）")
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .header("OpenAI-Beta", "realtime=v1")
            .build()
        ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (myGen != generation) return
                log("识别连接 #$myGen 已打开，等待 session.created")
                listener.onStatus("已连接，正在初始化…")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handle(myGen, webSocket, text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handle(myGen, webSocket, bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                log("识别连接 #$myGen 被服务器关闭：code=$code reason=$reason")
                webSocket.close(1000, null)
                onDisconnected(myGen, code, reason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val body = try {
                    response?.body?.string()?.take(500)
                } catch (e: Exception) {
                    null
                }
                log(
                    "识别连接 #$myGen 失败：${t.javaClass.simpleName}: ${t.message} · " +
                        "HTTP ${response?.code} ${body.orEmpty()}"
                )
                // 证书不被信任：看看是谁签发的证书，判断是哪个网络或软件在拦截
                if (TlsCheck.isCertError(t)) {
                    log("证书诊断：${TlsCheck.describePeer(WS_HOSTS[regionIndex.coerceIn(WS_HOSTS.indices)].removePrefix("wss://"))}")
                }
                val reason = listOfNotNull(
                    body?.let { extractMessage(it) },
                    response?.message?.takeIf { it.isNotBlank() },
                    t.message,
                ).firstOrNull() ?: t.javaClass.simpleName
                onDisconnected(myGen, response?.code ?: -1, reason)
            }
        })
        schedule(SETUP_TIMEOUT_MS) {
            if (myGen == generation && !ready && !stopped) {
                log("识别连接 #$myGen 初始化超时（${SETUP_TIMEOUT_MS / 1000} 秒没收到 session.updated）")
                ws?.cancel()
                onDisconnected(myGen, -1, lastError ?: "初始化超时")
            }
        }
    }

    private fun sessionUpdate(): String {
        val opus = audio.format.decideForSession()
        val session = JSONObject()
            .put("modalities", JSONArray().put("text"))
            .put("input_audio_format", if (opus) "opus" else "pcm")
            .put("sample_rate", 16000)
            .put(
                "turn_detection",
                JSONObject()
                    .put("type", "server_vad")
                    // 文档建议用 0.0（默认 0.2）：更容易把小声、有背景音的说话判定为语音
                    .put("threshold", 0.0)
                    .put("silence_duration_ms", SILENCE_MS)
            )
        // 不指定 language 时自动识别
        if (sourceLang.isNotEmpty()) {
            session.put("input_audio_transcription", JSONObject().put("language", sourceLang))
        }
        return JSONObject()
            .put("event_id", "event_" + SystemClock.elapsedRealtime())
            .put("type", "session.update")
            .put("session", session)
            .toString()
    }

    private fun handle(gen: Int, socket: WebSocket, raw: String) {
        if (gen != generation) return
        val msg = try {
            JSONObject(raw)
        } catch (e: Exception) {
            return
        }
        audio.backlog.noteServerActivity()
        val type = msg.optString("type")
        when (type) {
            // 服务器判断“有人开始说话 / 说完了”：记下来，方便分清是没听到还是听到了没识别出来
            "input_audio_buffer.speech_started" -> log("#$gen 服务器检测到开始说话（${msg.optInt("audio_start_ms")} ms）")
            "input_audio_buffer.speech_stopped" -> {
                // 服务器在它收到的声音里第几毫秒判定说完；和已经交出去的声音比，就知道它落后多少
                val end = msg.optLong("audio_end_ms")
                val lag = audio.serverLagMs(end, SILENCE_MS.toLong())
                log("#$gen 服务器检测到说话结束（$end ms，比实际晚约 ${"%.1f".format(lag / 1000.0)} 秒）")
            }
            else -> if (type !in QUIET_TYPES) log("#$gen 收到 $type：${LogStore.clip(raw, 300)}")
        }

        when (type) {
            "session.created" -> {
                curItem = ""
                consumed = ""
                val update = sessionUpdate()
                log("#$gen 发送设置：$update")
                socket.send(update)
            }
            "session.updated" -> {
                connectedAt = SystemClock.elapsedRealtime()
                ready = true
                listener.onStatus(
                    if (sourceLang.isEmpty()) "● 正在聆听（自动识别语言）" else "● 正在聆听"
                )
            }
            "conversation.item.input_audio_transcription.text" ->
                onPartial(msg.optString("item_id"), msg.optString("text"), msg.optString("stash"))
            "conversation.item.input_audio_transcription.completed" ->
                onCompleted(msg.optString("item_id"), msg.optString("transcript"))
            "conversation.item.input_audio_transcription.failed" -> {
                // 这段话识别失败：丢掉它的临时文字，继续下一段
                curItem = ""
                consumed = ""
                listener.onInputPreview("")
                setPartial("")
            }
            "error" -> {
                val err = msg.optJSONObject("error")
                val text = listOf(err?.optString("code").orEmpty(), err?.optString("message").orEmpty())
                    .filter { it.isNotBlank() }.joinToString("：")
                lastError = text
                if (audio.format.isFormatError(text)) {
                    // 服务器不接受 Opus：改回 PCM 重连
                    audio.format.fallBack("服务器报错：$text")
                    retryingFormat = true
                    socket.cancel()
                } else if (isFatal(-1, text)) {
                    synchronized(this) {
                        if (gen != generation || stopped) return
                        stopped = true
                        generation++
                    }
                    log("出现无法重试的错误，停止：$text")
                    socket.close(1000, null)
                    listener.onFatal(friendlyError(-1, text))
                } else {
                    listener.onStatus("服务器提示：$text")
                }
            }
        }
    }

    /** 这段话到目前为止的识别结果：confirmed 不会再变，stash 还会变。 */
    private fun onPartial(itemId: String, confirmed: String, stash: String) {
        audio.format.noteText(confirmed + stash)
        if (itemId != curItem) {
            curItem = itemId
            consumed = ""
        }
        // 已确认的部分里有说完的句子：先切出去翻译，不等整段话结束
        if (confirmed.startsWith(consumed)) {
            val rest = confirmed.substring(consumed.length)
            val cut = lastSentenceEnd(rest)
            if (cut >= MIN_CUT_CHARS) {
                val piece = rest.substring(0, cut)
                consumed += piece
                emitFinal(piece)
            }
        }
        val full = confirmed + stash
        val remaining = (if (full.startsWith(consumed)) full.substring(consumed.length) else full.drop(consumed.length))
            .trim()
        listener.onInputPreview(remaining)
        setPartial(remaining)
    }

    private fun onCompleted(itemId: String, transcript: String) {
        audio.format.noteText(transcript)
        val done = if (itemId == curItem) consumed else ""
        curItem = ""
        consumed = ""
        val rest = if (transcript.startsWith(done)) transcript.substring(done.length) else transcript.drop(done.length)
        listener.onInputPreview("")
        setPartial("")
        if (rest.isNotBlank()) emitFinal(rest)
    }

    /** rest 里最后一个句末标点之后的位置；没有返回 -1。句点后面要跟空白才算（避开 3.5 这种）。 */
    private fun lastSentenceEnd(rest: String): Int {
        for (i in rest.indices.reversed()) {
            val c = rest[i]
            if (c in HARD_ENDS) return i + 1
            if (c == '.' && i + 1 < rest.length && rest[i + 1].isWhitespace()) return i + 1
        }
        return -1
    }

    /** 一段说完的原文：显示出来，交给段落翻译。 */
    private fun emitFinal(piece: String) {
        val text = piece.trim()
        if (text.isEmpty()) return
        log("原文：${LogStore.clip(text)}")
        listener.onInputPreview("")
        listener.onInput("$text ")
        paragraphs.onSegment(text)
    }

    private fun setPartial(text: String) {
        paragraphs.onPartial(text)
    }

    override fun sendAudio(pcm: ByteArray) {
        if (stopped) return
        val socket = ws
        when (audio.send(if (ready) socket else null, pcm)) {
            AliAudioSender.Result.OK -> {}
            AliAudioSender.Result.RECONNECT -> {
                // 这条连接发不动了：强制断开，onFailure 里会重连（不算失败）
                uplinkReconnect = true
                socket?.cancel()
            }
            AliAudioSender.Result.FORMAT_FALLBACK -> {
                // Opus 看起来不行：已改回 PCM，换一条连接（不算失败）
                retryingFormat = true
                socket?.cancel()
            }
        }
    }

    @Synchronized
    private fun onDisconnected(gen: Int, code: Int, reason: String) {
        if (gen != generation || stopped) return
        val wasReady = ready
        generation++
        ready = false
        val why = reason.ifBlank { lastError ?: "code $code" }
        if (retryingFormat || (!wasReady && audio.format.isFormatError(why))) {
            // 因为上传格式重连：马上用 PCM 重连，不算失败
            if (!retryingFormat) audio.format.fallBack("连接被拒：$why")
            retryingFormat = false
            uplinkReconnect = false
            val requeued = audio.backlog.requeueSent()
            log("改上传格式后重连（$why），重发 ${requeued / 10.0} 秒音频")
            listener.onStatus("换一种上传格式重连…")
            schedule(300) { connect() }
            return
        }
        val lived = if (connectedAt > 0) SystemClock.elapsedRealtime() - connectedAt else 0L
        // 因为网速慢主动换的连接不算失败：网络慢时应该一直重试，而不是报错停止
        val slow = uplinkReconnect
        uplinkReconnect = false
        failures = when {
            slow -> failures
            lived > 30_000 -> 0
            else -> failures + 1
        }
        if (isFatal(code, why) || failures >= MAX_FAILURES) {
            stopped = true
            log("放弃重连（连续失败 $failures 次，code=$code，$why）")
            listener.onFatal(friendlyError(code, why))
            return
        }
        val requeued = audio.backlog.requeueSent()
        listener.onStatus("重新连接中…（$why）")
        val delay = if (slow || failures <= 1) 300L else minOf(5_000L, 500L shl failures)
        log(
            "断开（code=$code，$why，连接存活 ${lived / 1000} 秒），$delay 毫秒后重连，" +
                "连续失败 $failures 次，重发 ${requeued / 10.0} 秒音频"
        )
        schedule(delay) { connect() }
    }

    // ================= 错误说明 =================

    private fun extractMessage(body: String): String? = try {
        val json = JSONObject(body)
        val err = json.optJSONObject("error")
        listOf(
            err?.optString("code") ?: json.optString("code"),
            err?.optString("message") ?: json.optString("message"),
        ).filter { it.isNotBlank() }.joinToString("：").ifBlank { null }
    } catch (e: Exception) {
        body.trim().takeIf { it.isNotEmpty() }?.take(200)
    }

    private fun isFatal(code: Int, reason: String): Boolean {
        val r = reason.lowercase()
        return TlsCheck.isCertError(reason) ||
            code == 400 || code == 401 || code == 403 || code == 404 ||
            r.contains("invalidapikey") || r.contains("invalid api") || r.contains("api key") ||
            r.contains("api-key") || r.contains("arrearage") || r.contains("accessdenied") ||
            r.contains("access denied") || r.contains("model_not_found") ||
            r.contains("modelnotfound") || r.contains("model not found") ||
            r.contains("not exist") || r.contains("invalid_value") || r.contains("invalidparameter")
    }

    private fun friendlyError(code: Int, reason: String): String {
        val r = reason.lowercase()
        return when {
            TlsCheck.isCertError(reason) -> TlsCheck.FRIENDLY
            r.contains("arrearage") ->
                "阿里云账户欠费或免费额度已用完，请到百炼控制台查看。"
            code == 401 || r.contains("invalidapikey") || r.contains("invalid api") ||
                r.contains("api key") || r.contains("api-key") ->
                "通义千问 API Key 无效，或与所选地域不符（北京和新加坡的 Key 不通用）。"
            code == 403 || r.contains("accessdenied") || r.contains("access denied") ->
                "这个 Key 没有使用快速字幕所需模型（$ASR_MODEL 或翻译模型）的权限：$reason"
            code == 404 || r.contains("model_not_found") || r.contains("modelnotfound") ||
                r.contains("model not found") || r.contains("not exist") ->
                "所选地域找不到快速字幕所需的模型（$ASR_MODEL 或翻译模型）：$reason"
            else -> "快速字幕连接失败：$reason"
        }
    }

    private fun log(message: String) {
        LogStore.log("快速", message)
    }

    private fun schedule(delayMs: Long, block: () -> Unit) {
        try {
            scheduler.schedule(Runnable { block() }, delayMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            // 已经停止
        }
    }

    override fun stop() {
        stopped = true
        synchronized(this) { generation++ }
        ws?.let {
            it.send("{\"type\":\"session.finish\"}")
            it.closeThenCancel("stop")
        }
        ws = null
        paragraphs.stop()
        audio.clear()
        audio.release()
        scheduler.shutdownNow()
        translateHttp.dispatcher.cancelAll()
        http.dispatcher.executorService.shutdown()
    }

    companion object {
        const val ASR_MODEL = "qwen3-asr-flash-realtime"
        /** 写进日志的翻译模型说明。 */
        val MT_DESCRIPTION = DashScopeTranslateBackend.MODELS.joinToString(" → ")
        private val WS_HOSTS = arrayOf(
            "wss://dashscope.aliyuncs.com",
            "wss://dashscope-intl.aliyuncs.com",
        )
        private val HTTP_HOSTS = arrayOf(
            "https://dashscope.aliyuncs.com",
            "https://dashscope-intl.aliyuncs.com",
        )
        private const val SETUP_TIMEOUT_MS = 15_000L
        private const val MAX_FAILURES = 6
        /** 停顿多久算一段话说完（文档建议 400）。 */
        private const val SILENCE_MS = 400
        /** 从已确认文字里提前切出一句，至少要这么长。 */
        private const val MIN_CUT_CHARS = 6
        private val HARD_ENDS = setOf('。', '！', '？', '!', '?')

        private val QUIET_TYPES = setOf(
            "conversation.item.input_audio_transcription.text",
            "conversation.item.input_audio_transcription.completed",
            "conversation.item.created",
            "input_audio_buffer.committed",
        )
    }
}
