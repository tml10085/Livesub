package app.livesub

import android.os.SystemClock
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 快速字幕：识别和翻译分开做，都用阿里云百炼（和通义千问同一个 Key）。
 *
 * 1. 实时语音识别 qwen3-asr-flash-realtime（WebSocket）：边说边返回原文。
 *    每条 …transcription.text 事件里，text 是这段话已确认的部分，stash 是还会变的部分，
 *    两者都是“到目前为止的全部”，不是新增片段；…transcription.completed 给出整段定稿。
 * 2. 文字翻译 qwen-mt-flash（HTTP）：
 *    - 一句话说完（定稿，或已确认部分里出现句末标点）→ 整句翻译，作为确定的译文；
 *    - 还在说的半句 → 每隔一小会儿翻译一次，作为临时译文显示，说完后被整句译文替换。
 *    同一时间只发一个翻译请求，整句优先，保证字幕按说话顺序出现。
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
    /** 翻译的目标语言英文名，例如 Chinese。 */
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

    // ---- 翻译队列（用 tl 加锁）----
    private val tl = Any()
    private val finals = ArrayDeque<String>()
    private var partial = ""
    private var lastPartialSent = ""
    private var lastPartialAt = 0L
    private var partialInterval = PARTIAL_INTERVAL_MS
    private var inFlight = false
    private var pumpScheduled = false
    private var requestSeq = 0
    /** 正在进行的翻译请求；一句说完时如果它只是半句翻译，就取消它，让整句马上翻译。 */
    private var currentCall: Call? = null
    private var currentIsFinal = false
    private var canceledId = -1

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

    /** 一句说完的原文：显示出来，并排队翻译。 */
    private fun emitFinal(piece: String) {
        val text = piece.trim()
        if (text.isEmpty()) return
        log("原文：${LogStore.clip(text)}")
        listener.onInputPreview("")
        listener.onInput("$text ")
        synchronized(tl) {
            finals.addLast(text)
            partial = ""
            // 半句翻译还在路上：它的结果已经没用了，取消掉，不让整句等它
            if (inFlight && !currentIsFinal) {
                canceledId = requestSeq
                currentCall?.cancel()
            }
        }
        pump()
    }

    private fun setPartial(text: String) {
        synchronized(tl) { partial = text }
        if (text.isNotEmpty()) pump()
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

    // ================= 翻译 =================

    /** 有空就发下一个翻译请求：整句优先，其次是变化了的半句。 */
    private fun pump() {
        var text = ""
        var isFinal = false
        var id = 0
        synchronized(tl) {
            if (stopped || inFlight) return
            val now = SystemClock.elapsedRealtime()
            if (finals.isNotEmpty()) {
                // 积压多了就合并成一次，尽快追上
                text = if (finals.size >= 3) {
                    finals.joinToString(" ").also { finals.clear() }
                } else {
                    finals.removeFirst()
                }
                isFinal = true
            } else if (partial.length >= MIN_PARTIAL_CHARS && partial != lastPartialSent) {
                val wait = lastPartialAt + partialInterval - now
                if (wait > 0) {
                    if (!pumpScheduled) {
                        pumpScheduled = true
                        schedule(wait) {
                            synchronized(tl) { pumpScheduled = false }
                            pump()
                        }
                    }
                    return
                }
                text = partial.takeLast(MAX_PARTIAL_CHARS)
                lastPartialSent = partial
                lastPartialAt = now
            } else {
                return
            }
            inFlight = true
            id = ++requestSeq
        }
        translate(id, text, isFinal, if (isFinal) FINAL_RETRIES else 0)
    }

    private fun translate(id: Int, text: String, isFinal: Boolean, retriesLeft: Int) {
        val body = JSONObject()
            .put("model", MT_MODEL)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", text)))
            .put(
                "translation_options",
                JSONObject().put("source_lang", "auto").put("target_lang", targetLangName)
            )
            .toString()
        val request = Request.Builder()
            .url(HTTP_HOSTS[regionIndex.coerceIn(HTTP_HOSTS.indices)] + "/compatible-mode/v1/chat/completions")
            .header("Authorization", "Bearer $apiKey")
            .post(body.toRequestBody(JSON_TYPE))
            .build()
        val started = SystemClock.elapsedRealtime()
        val call = translateHttp.newCall(request)
        synchronized(tl) {
            currentCall = call
            currentIsFinal = isFinal
        }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                onTranslateError(id, text, isFinal, retriesLeft, -1, e.message ?: e.javaClass.simpleName, started)
            }

            override fun onResponse(call: Call, response: Response) {
                val raw = try {
                    response.use { it.body?.string().orEmpty() }
                } catch (e: Exception) {
                    ""
                }
                if (!response.isSuccessful) {
                    val why = extractMessage(raw) ?: "HTTP ${response.code}"
                    onTranslateError(id, text, isFinal, retriesLeft, response.code, why, started)
                    return
                }
                val result = try {
                    JSONObject(raw).getJSONArray("choices").getJSONObject(0)
                        .getJSONObject("message").optString("content").trim()
                } catch (e: Exception) {
                    ""
                }
                onTranslated(id, text, isFinal, result, SystemClock.elapsedRealtime() - started)
            }
        })
    }

    private fun onTranslated(id: Int, source: String, isFinal: Boolean, result: String, tookMs: Long) {
        if (stopped) return
        var showPartial = false
        synchronized(tl) {
            inFlight = false
            if (partialInterval > PARTIAL_INTERVAL_MS) partialInterval -= 100
            // 半句译文回来时这句已经说完（整句在排队）或已经没有半句了：过期，不显示
            showPartial = !isFinal && finals.isEmpty() && partial.isNotEmpty()
        }
        if (isFinal) {
            log("译文 #$id（整句，${tookMs} 毫秒）：${LogStore.clip(result)}")
            listener.onOutputPreview("")
            if (result.isNotEmpty()) listener.onOutput(result)
            listener.onTurnComplete()
        } else {
            log("译文 #$id（半句，${tookMs} 毫秒${if (showPartial) "" else "，已过期"}）：${LogStore.clip(result)}")
            if (showPartial && result.isNotEmpty()) listener.onOutputPreview(result)
        }
        pump()
    }

    private fun onTranslateError(
        id: Int, text: String, isFinal: Boolean, retriesLeft: Int, code: Int, why: String, started: Long,
    ) {
        if (stopped) return
        if (!isFinal && synchronized(tl) { id == canceledId }) {
            // 是我们自己取消的半句翻译
            synchronized(tl) { inFlight = false }
            pump()
            return
        }
        log(
            "翻译 #$id 失败（${if (isFinal) "整句" else "半句"}，HTTP $code，" +
                "${SystemClock.elapsedRealtime() - started} 毫秒）：$why"
        )
        if (code == 400 || code == 401 || code == 403 || code == 404 || isFatal(code, why)) {
            synchronized(this) {
                if (stopped) return
                stopped = true
                generation++
            }
            ws?.closeThenCancel("fatal")
            listener.onFatal(friendlyError(code, "翻译模型 $MT_MODEL：$why"))
            return
        }
        if (code == 429) {
            // 被限速：半句翻译少发一些
            synchronized(tl) { partialInterval = minOf(5000L, partialInterval * 2) }
        }
        if (isFinal && retriesLeft > 0) {
            schedule(if (code == 429) 1000L else 200L) { translate(id, text, true, retriesLeft - 1) }
            return
        }
        synchronized(tl) { inFlight = false }
        if (isFinal) {
            // 这句翻译不出来：跳过，原文还在字幕上
            listener.onOutputPreview("")
            listener.onTurnComplete()
            listener.onStatus("有一句翻译失败（$why）")
        }
        pump()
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
                "这个 Key 没有使用快速字幕所需模型（$ASR_MODEL、$MT_MODEL）的权限：$reason"
            code == 404 || r.contains("model_not_found") || r.contains("modelnotfound") ||
                r.contains("model not found") || r.contains("not exist") ->
                "所选地域找不到快速字幕所需的模型（$ASR_MODEL、$MT_MODEL）：$reason"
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
        audio.clear()
        audio.release()
        scheduler.shutdownNow()
        translateHttp.dispatcher.cancelAll()
        http.dispatcher.executorService.shutdown()
    }

    companion object {
        const val ASR_MODEL = "qwen3-asr-flash-realtime"
        const val MT_MODEL = "qwen-mt-flash"
        private val WS_HOSTS = arrayOf(
            "wss://dashscope.aliyuncs.com",
            "wss://dashscope-intl.aliyuncs.com",
        )
        private val HTTP_HOSTS = arrayOf(
            "https://dashscope.aliyuncs.com",
            "https://dashscope-intl.aliyuncs.com",
        )
        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val SETUP_TIMEOUT_MS = 15_000L
        private const val MAX_FAILURES = 6
        /** 停顿多久算一段话说完（文档建议 400）。 */
        private const val SILENCE_MS = 400
        /** 半句至少这么长才翻译；太长时只翻译最后一段。 */
        private const val MIN_PARTIAL_CHARS = 4
        private const val MAX_PARTIAL_CHARS = 160
        private const val PARTIAL_INTERVAL_MS = 800L
        /** 从已确认文字里提前切出一句，至少要这么长。 */
        private const val MIN_CUT_CHARS = 6
        private const val FINAL_RETRIES = 2
        private val HARD_ENDS = setOf('。', '！', '？', '!', '?')

        private val QUIET_TYPES = setOf(
            "conversation.item.input_audio_transcription.text",
            "conversation.item.input_audio_transcription.completed",
            "conversation.item.created",
            "input_audio_buffer.committed",
        )
    }
}
