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
 * 连接阿里云百炼的 Qwen 实时音视频翻译（qwen3.x-livetranslate-flash-realtime）。
 * 文档：help.aliyun.com/zh/model-studio/qwen3-5-livetranslate-flash-realtime
 *
 * 流程：连上 → 收到 session.created → 发 session.update（只要文字输出）→
 * 收到 session.updated 后开始发音频（input_audio_buffer.append，16 kHz PCM，Base64）。
 *
 * 两代模型返回文字的事件不同，这里都处理：
 * - qwen3.8：…input_audio_transcription.delta / response.text.delta，delta 是新增的一段。
 * - qwen3.5：…input_audio_transcription.text / response.text.text，text 是确认的文字，
 *   stash 是还可能被改的临时文字。
 * 最后都会有 completed / done 事件给出整句。
 *
 * 用的是旧的共享域名（dashscope / dashscope-intl），这样只需要 API Key，不需要业务空间 ID。
 * 官方说明这两个域名仍可正常使用。
 */
class QwenLiveClient(
    private val apiKey: String,
    private val model: String,
    /** 0 = 北京，1 = 新加坡。 */
    private val regionIndex: Int,
    /** 目标语言代码，例如 zh。 */
    private val targetLang: String,
    /** 源语言代码（ko、ja…），空字符串 = 自动识别。只有 qwen3.5 支持指定。 */
    private val sourceLang: String,
    private val listener: Translator.Listener,
    /** 自定义词表（原文 → 译文），只有 qwen3.8 支持。 */
    private val phrases: Map<String, String> = emptyMap(),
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
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    /** 正在因为改上传格式而重连，这次断开不算失败。 */
    @Volatile private var retryingFormat = false
    /** 因为上传太慢主动换连接，这次断开不算失败。 */
    @Volatile private var uplinkReconnect = false
    /** 最后一次收到服务器消息的时间。 */
    @Volatile private var lastServerAt = 0L
    private val idleRefresh = IdleRefresh()

    @Volatile private var ws: WebSocket? = null
    @Volatile private var ready = false
    @Volatile private var stopped = false
    @Volatile private var generation = 0
    @Volatile private var connectedAt = 0L
    @Volatile private var failures = 0
    /** 最近一次 error 事件的内容，连接断开时用来说明原因。 */
    @Volatile private var lastError: String? = null

    /** 每句话已经交给界面的文字（key：in:/out: + item_id），用来从累计文字里算出新增部分。 */
    private val emitted = HashMap<String, String>()

    private val isNewGen: Boolean = model.startsWith("qwen3.8")

    /**
     * 发音人字段放在哪里：0 = session.voice，1 = session.audio.output.voice，2 = 两处都放，
     * -1 = 还没定（看服务器 session.created 里默认配置的写法再定）。
     * 只要文字也得指定一个模型支持的发音人：旧共享域名默认配的 Chelsie，qwen3.8 不支持。
     * 文档两处写法不一致，所以服务器报发音人错误时换下一种写法重试。
     */
    @Volatile private var voiceLayout = -1
    @Volatile private var voiceRetries = 0
    /** 正在因为发音人设置被拒而重试，这次断开不算失败。 */
    @Volatile private var retryingVoice = false

    override fun start() {
        stopped = false
        connect()
    }

    @Synchronized
    private fun connect() {
        if (stopped) return
        ready = false
        connectedAt = 0L
        lastError = null
        synchronized(emitted) { emitted.clear() }
        val myGen = ++generation
        val url = HOSTS[regionIndex.coerceIn(HOSTS.indices)] + "/api-ws/v1/realtime?model=" + model
        log("连接 #$myGen 开始（$url）")
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .build()
        ws = newSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (myGen != generation) return
                log("连接 #$myGen 已打开，等待 session.created")
                listener.onStatus(tr(R.string.status_connected_init))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handle(myGen, webSocket, text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handle(myGen, webSocket, bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                log("连接 #$myGen 被服务器关闭：code=$code reason=$reason")
                webSocket.close(1000, null)
                onDisconnected(myGen, code, reason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                // 握手失败时服务器通常在正文里写了原因（例如 Key 无效）
                val body = try {
                    response?.body?.string()?.take(500)
                } catch (e: Exception) {
                    null
                }
                log(
                    "连接 #$myGen 失败：${t.javaClass.simpleName}: ${t.message} · " +
                        "HTTP ${response?.code} ${body.orEmpty()}"
                )
                // 证书不被信任：看看是谁签发的证书，判断是哪个网络或软件在拦截
                if (TlsCheck.isCertError(t)) {
                    log("证书诊断：${TlsCheck.describePeer(HOSTS[regionIndex.coerceIn(HOSTS.indices)].removePrefix("wss://"))}")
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
                log("连接 #$myGen 初始化超时（${SETUP_TIMEOUT_MS / 1000} 秒没收到 session.updated）")
                ws?.cancel()
                onDisconnected(myGen, -1, lastError ?: "初始化超时")
            }
        }
    }

    /** 从服务器给的默认配置里看发音人字段放在哪一层。 */
    private fun detectVoiceLayout(created: JSONObject): Int {
        val session = created.optJSONObject("session")
        return when {
            session?.optJSONObject("audio")?.optJSONObject("output")?.has("voice") == true -> 1
            session?.has("voice") == true -> 0
            isNewGen -> 1
            else -> 0
        }
    }

    /** 换下一种发音人写法；三种都试过了返回 false。 */
    private fun nextVoiceLayout(): Boolean {
        if (voiceRetries >= 2) return false
        voiceLayout = if (voiceRetries == 0) (if (voiceLayout == 1) 0 else 1) else 2
        voiceRetries++
        return true
    }

    private fun sessionUpdate(): String {
        val opus = audio.format.decideForSession()
        val translation = JSONObject().put("language", targetLang)
        if (isNewGen && phrases.isNotEmpty()) {
            translation.put("corpus", JSONObject().put("phrases", JSONObject(phrases as Map<*, *>)))
        }
        val session = JSONObject().put("translation", translation)
        if (voiceLayout == 0 || voiceLayout == 2) session.put("voice", VOICE)
        val audioConfig = JSONObject()
        if (voiceLayout == 1 || voiceLayout == 2) audioConfig.put("output", JSONObject().put("voice", VOICE))
        // qwen3.8：上传格式写在 audio.input.format。断句方式不再显式设置，用服务器默认的
        // （10 月 22 日效果好的版本就没设；显式设置可能改变服务器断句，出字变得又大又慢）
        if (isNewGen && opus) {
            audioConfig.put(
                "input", JSONObject().put("format", JSONObject().put("type", "opus").put("sample_rate", 16000))
            )
        }
        if (audioConfig.length() > 0) session.put("audio", audioConfig)
        if (isNewGen) {
            // qwen3.8：原文识别默认开启；自动识别源语言
            session.put("output_modalities", JSONArray().put("text"))
        } else {
            // qwen3.5：要显式打开原文识别；不指定 language 时自动识别源语言
            session.put("modalities", JSONArray().put("text"))
            session.put("input_audio_format", if (opus) "opus" else "pcm")
            session.put("sample_rate", 16000)
            val transcription = JSONObject().put("model", "qwen3-asr-flash-realtime")
            if (sourceLang.isNotEmpty()) transcription.put("language", sourceLang)
            session.put("input_audio_transcription", transcription)
            // 停顿 0.4 秒就算一句说完（默认 1 秒），译文出得更快
            session.put(
                "turn_detection",
                JSONObject().put("type", "server_vad").put("threshold", 0.2).put("silence_duration_ms", 400)
            )
        }
        return JSONObject()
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
        lastServerAt = SystemClock.elapsedRealtime()
        val type = msg.optString("type")
        // 会话配置完整记下来，方便核对服务器实际用的断句参数
        val clip = if (type == "session.created" || type == "session.updated") 2000 else 300
        when {
            type in QUIET_TYPES -> {}
            // 每个小分句都会来一条，内容没用，只记一下
            type == "response.inference_unit_finished" -> log("#$gen 一小句结束")
            else -> log("#$gen 收到 $type：${LogStore.clip(raw, clip)}")
        }
        if (type == "input_audio_buffer.speech_stopped" && msg.has("audio_end_ms")) {
            // 服务器在它收到的声音里第几毫秒判定说完；和已经交出去的声音比，就知道它落后多少（含判定说完要等的静音）
            val end = msg.optLong("audio_end_ms")
            log("#$gen 服务器检测到说话结束（$end ms，比实际晚约 ${"%.1f".format(audio.serverLagMs(end, 0) / 1000.0)} 秒）")
        }

        when (type) {
            "session.created" -> {
                if (voiceLayout < 0) voiceLayout = detectVoiceLayout(msg)
                val update = sessionUpdate()
                log("#$gen 发送设置：$update")
                socket.send(update)
            }
            "session.updated" -> {
                ready = true
                retryingVoice = false
                connectedAt = SystemClock.elapsedRealtime()
                listener.onStatus(tr(R.string.status_listening_auto))
            }

            // ---- 原文 ----
            "conversation.item.input_audio_transcription.delta" ->
                appendDelta("in:" + msg.optString("item_id"), msg.optString("delta"), input = true)
            "conversation.item.input_audio_transcription.text" ->
                confirmed(
                    "in:" + msg.optString("item_id"),
                    msg.optString("text"), msg.optString("stash"), input = true
                )
            "conversation.item.input_audio_transcription.completed" ->
                finished("in:" + msg.optString("item_id"), msg.optString("transcript"), input = true)
            "conversation.item.input_audio_transcription.failed" ->
                log("#$gen 原文识别失败：${LogStore.clip(raw, 300)}")

            // ---- 译文 ----
            "response.text.delta", "response.audio_transcript.delta" ->
                appendDelta("out:" + msg.optString("item_id"), msg.optString("delta"), input = false)
            "response.text.text", "response.audio_transcript.text" ->
                confirmed(
                    "out:" + msg.optString("item_id"),
                    msg.optString("text"), msg.optString("stash"), input = false
                )
            "response.text.done" ->
                finished("out:" + msg.optString("item_id"), msg.optString("text"), input = false)
            "response.audio_transcript.done" ->
                finished("out:" + msg.optString("item_id"), msg.optString("transcript"), input = false)
            "response.done" -> {
                val response = msg.optJSONObject("response")
                val status = response?.optString("status").orEmpty()
                log("#$gen 一句结束（$status）用量：${response?.optJSONObject("usage") ?: "无"}")
                failures = 0
                listener.onTurnComplete()
            }

            "error" -> {
                val err = msg.optJSONObject("error")
                val code = err?.optString("code").orEmpty()
                val message = err?.optString("message").orEmpty()
                val text = listOf(code, message).filter { it.isNotBlank() }.joinToString("：")
                lastError = text
                if (audio.format.isFormatError(text)) {
                    // 服务器不接受 Opus：改回 PCM 重连
                    audio.format.fallBack("服务器报错：$text")
                    retryingFormat = true
                    socket.cancel()
                } else if (!ready && text.lowercase().contains("voice") && nextVoiceLayout()) {
                    // 发音人写法不对：换一种写法。连接还在就直接重发设置，被关掉的话重连时用新写法
                    retryingVoice = true
                    val update = sessionUpdate()
                    log("#$gen 发音人设置被拒（$text），换写法 $voiceLayout 重发：$update")
                    listener.onStatus(tr(R.string.status_retry_setup))
                    socket.send(update)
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
                    listener.onStatus(tr(R.string.status_server_note, text))
                }
            }
        }
    }

    // ---- 文字拼接 ----

    /** delta 事件：直接是新增的一段。 */
    private fun appendDelta(key: String, delta: String, input: Boolean) {
        if (delta.isEmpty()) return
        synchronized(emitted) {
            emitted[key] = emitted[key].orEmpty() + delta
            trimEmitted()
        }
        emit(delta, input)
    }

    /**
     * text + stash 事件。文档对 text 是“累计的已确认文字”还是“新增一段”说得不一致，
     * 所以两种都兼容：text 以已经显示过的文字开头 → 只取后面多出来的；否则当作新增一段。
     */
    private fun confirmed(key: String, text: String, stash: String, input: Boolean) {
        var added = ""
        if (text.isNotEmpty()) {
            synchronized(emitted) {
                val before = emitted[key].orEmpty()
                added = when {
                    before.isNotEmpty() && text.startsWith(before) -> text.substring(before.length)
                    else -> text
                }
                if (added.isNotEmpty()) emitted[key] = before + added
                trimEmitted()
            }
        }
        if (added.isNotEmpty()) emit(added, input)
        if (input) listener.onInputPreview(stash) else listener.onOutputPreview(stash)
    }

    /** 整句结束：如果整句比已显示的多出一截（例如最后的标点），补上。 */
    private fun finished(key: String, full: String, input: Boolean) {
        var added = ""
        synchronized(emitted) {
            val before = emitted.remove(key).orEmpty()
            if (full.startsWith(before)) added = full.substring(before.length)
        }
        if (added.isNotEmpty()) emit(added, input)
        if (input) listener.onInputPreview("") else listener.onOutputPreview("")
    }

    private fun emit(text: String, input: Boolean) {
        audio.format.noteText(text)
        if (input) {
            log("原文：${LogStore.clip(text)}")
            listener.onInput(text)
        } else {
            log("译文：${LogStore.clip(text)}")
            listener.onOutput(text)
        }
    }

    /** 正常情况下每句结束都会删掉；防止漏掉 done 事件时越积越多。 */
    private fun trimEmitted() {
        if (emitted.size > 64) emitted.clear()
    }

    override fun sendAudio(pcm: ByteArray) {
        if (stopped) return
        val socket = ws
        if (ready && socket != null &&
            idleRefresh.check(SystemClock.elapsedRealtime(), pcm, lastServerAt, connectedAt)
        ) {
            log("服务器 ${IdleRefresh.SERVER_IDLE_MS / 1000} 秒以上没有消息，趁现在安静换一条新连接，免得开始说话时卡住")
            uplinkReconnect = true
            socket.cancel()
            return
        }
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
            listener.onStatus(tr(R.string.status_retry_upload))
            schedule(300) { connect() }
            return
        }
        if (retryingVoice || (!wasReady && why.lowercase().contains("voice") && nextVoiceLayout())) {
            // 服务器因为发音人设置关了连接：用新写法马上重连，不算失败
            retryingVoice = false
            log("连接在调整发音人设置时断开（$why），用写法 $voiceLayout 重连")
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
        // 发出去但服务器没回应的音频，重连后重发
        val requeued = audio.backlog.requeueSent()
        listener.onStatus(tr(R.string.status_reconnecting, why))
        val delay = if (slow || failures <= 1) 300L else minOf(5_000L, 500L shl failures)
        log(
            "断开（code=$code，$why，连接存活 ${lived / 1000} 秒），$delay 毫秒后重连，" +
                "连续失败 $failures 次，重发 ${requeued / 10.0} 秒音频"
        )
        schedule(delay) { connect() }
    }

    /** 从服务器返回的 JSON 正文里取出错误说明。 */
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
            TlsCheck.isCertError(reason) -> TlsCheck.friendly()
            r.contains("arrearage") ->
                tr(R.string.qwen_err_arrears)
            code == 401 || r.contains("invalidapikey") || r.contains("invalid api") ||
                r.contains("api key") || r.contains("api-key") ->
                tr(R.string.qwen_err_key)
            code == 403 || r.contains("accessdenied") || r.contains("access denied") ->
                tr(R.string.qwen_err_perm, model, reason)
            code == 404 || r.contains("model_not_found") || r.contains("modelnotfound") ||
                r.contains("model not found") || r.contains("not exist") ->
                tr(R.string.qwen_err_model, model, reason)
            code == 429 || r.contains("throttl") || r.contains("rate limit") ->
                tr(R.string.qwen_err_rate)
            r.contains("invalid_value") || r.contains("invalidparameter") ->
                tr(R.string.qwen_err_setup, model, reason)
            else -> tr(R.string.qwen_err_other, reason)
        }
    }

    private fun log(message: String) {
        LogStore.log("Qwen", message)
    }

    private fun schedule(delayMs: Long, block: () -> Unit) {
        try {
            scheduler.schedule(Runnable { block() }, delayMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            // 已经停止
        }
    }

    /** 建连接。已经停止（OkHttp 的线程池已关闭）时会抛异常：不能让它从定时任务里漏出去把 App 弄崩溃。 */
    private fun newSocket(request: Request, listener: WebSocketListener): WebSocket? =
        try {
            http.newWebSocket(request, listener)
        } catch (e: Exception) {
            log("无法建立连接：${e.javaClass.simpleName}: ${e.message}")
            null
        }

    override fun stop() {
        stopped = true
        synchronized(this) { generation++ }
        ws?.let {
            // 礼貌地结束会话；不等回复直接关
            it.send("{\"type\":\"session.finish\"}")
            it.closeThenCancel("stop")
        }
        ws = null
        audio.clear()
        audio.release()
        scheduler.shutdownNow()
        http.dispatcher.executorService.shutdown()
    }

    companion object {
        private val HOSTS = arrayOf(
            "wss://dashscope.aliyuncs.com",
            "wss://dashscope-intl.aliyuncs.com",
        )
        private const val SETUP_TIMEOUT_MS = 15_000L
        /** qwen3.8 和 qwen3.5 文档里的默认发音人。 */
        private const val VOICE = "Tina"
        private const val MAX_FAILURES = 6

        /** 内容事件另外按“原文/译文”记录；这些不用再记原始消息。 */
        private val QUIET_TYPES = setOf(
            "conversation.item.input_audio_transcription.delta",
            "conversation.item.input_audio_transcription.text",
            "conversation.item.input_audio_transcription.completed",
            "response.text.delta", "response.text.text",
            "response.audio_transcript.delta", "response.audio_transcript.text",
            "response.audio.delta", "response.audio.done",
            "response.created", "response.output_item.added", "response.output_item.done",
            "response.content_part.added", "response.content_part.done",
            "conversation.item.created", "response.done",
            "input_audio_buffer.speech_started", "input_audio_buffer.speech_stopped",
        )
    }
}
