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
 * 连接 Gemini Live Translate（gemini-3.5-live-translate-preview）做同声传译。
 * 输入：16 kHz 单声道 16-bit PCM，每块 100 ms。
 * 输出：读取原文（inputTranscription）和译文（outputTranscription）的文字，译音丢弃不播放。
 *
 * 一个连接大约 10 分钟会被服务器关闭，所以在收到 goAway 或连了 9 分钟时换新连接。
 * 换连接时旧连接再保留几秒，让它把最后一句的结果发完。
 */
class GeminiLiveClient(
    private val apiKey: String,
    /** 目标语言代码，例如 zh-Hans。 */
    private val targetLang: String,
    /** 视频语言代码（ko、ja…），空字符串 = 自动识别。只作为原文识别的语言提示，接口不能指定翻译的源语言。 */
    private val sourceLang: String,
    private val listener: Translator.Listener,
) : Translator {

    private val http = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val backlog = AudioBacklog()
    /**
     * 按网络能发出去的速度发音频（和通义千问那边一样）：连接里最多排约 2 秒，其余留在 backlog，
     * 追不上太久就换连接。不这样的话网络慢时声音全堆进 OkHttp 的发送队列，字幕越来越晚，
     * 心跳也排在声音后面发不出去，连接被判断已断开、重连后又重发一遍声音（字幕重复）。
     */
    private val uplink = AudioUplink(backlog, { chunk -> frame(chunk) }, ::log)
    /** uplink 当前统计的是哪条连接（只在录音线程上访问）。 */
    private var uplinkSocket: WebSocket? = null
    /** 因为上传追不上主动断开的：重连不算失败。 */
    @Volatile private var uplinkReconnect = false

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
     * 设置消息的写法：官方 API 参考把转写开关放在 setup 顶层（0）；
     * 翻译文档示例放在 generationConfig 里（1）。先用 0，服务器拒绝时换 1 再试一次。
     */
    @Volatile private var setupLayout = 0
    private var triedOtherLayout = false

    /** 是否带上语言提示。服务器不接受时去掉再试，不影响翻译。 */
    @Volatile private var useLangHint = sourceLang.isNotEmpty()

    /**
     * 会话续接：服务器每隔一会儿发来一个句柄，换连接（约 9 分钟一次）或断线重连时带上它，
     * 新连接就接着原来的会话，保留前面的上下文（人名、话题），不用从零开始理解。
     */
    @Volatile private var resumeHandle: String? = null
    /** 当前这条连接是带着哪个句柄续接的；null 表示新会话。 */
    @Volatile private var resumingWith: String? = null
    /** 服务器不接受续接相关的设置时关掉。 */
    @Volatile private var useResumption = true

    override fun start() {
        stopped = false
        connect()
    }

    @Synchronized
    private fun connect() {
        if (stopped) return
        ready = false
        connectedAt = 0L
        val myGen = ++generation
        resumingWith = if (useResumption) resumeHandle else null
        log(
            "连接 #$myGen 开始（模型 $MODEL，设置写法 $setupLayout" +
                (if (resumingWith != null) "，续接之前的会话" else "") + "）"
        )
        val request = Request.Builder().url(WS_URL + apiKey).build()
        ws = newSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (myGen != generation) return
                val setup = setupMessage()
                log("连接 #$myGen 已打开，发送设置：$setup")
                webSocket.send(setup)
                listener.onStatus(tr(R.string.status_connected_init))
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
                // 证书不被信任：看看是谁签发的证书，判断是哪个网络或软件在拦截
                if (TlsCheck.isCertError(t)) log("证书诊断：${TlsCheck.describePeer(HOST)}")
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
        val translation = JSONObject()
            .put("targetLanguageCode", targetLang)
            .put("echoTargetLanguage", false)
        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put("translationConfig", translation)
        val setup = JSONObject()
            .put("model", "models/$MODEL")
            .put("generationConfig", generationConfig)
        val inputTranscription = JSONObject()
        if (useLangHint) {
            // 文档：languageCodes 是“音频里有哪些语言”的提示，省略时自动识别。中文用 zh-Hans
            inputTranscription.put(
                "languageCodes", JSONArray().put(if (sourceLang == "zh") "zh-Hans" else sourceLang)
            )
        }
        if (useResumption) {
            val resumption = JSONObject()
            resumingWith?.let { resumption.put("handle", it) }
            setup.put("sessionResumption", resumption)
            // 滑动窗口压缩上下文：会话可以一直延续，不会因为上下文太长被服务器结束
            setup.put("contextWindowCompression", JSONObject().put("slidingWindow", JSONObject()))
        }
        if (setupLayout == 0) {
            setup.put("inputAudioTranscription", inputTranscription)
            setup.put("outputAudioTranscription", JSONObject())
        } else {
            generationConfig.put("inputAudioTranscription", inputTranscription)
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
        if (isCurrent) backlog.noteServerActivity()
        val tag = if (isCurrent) "#$gen" else "#$gen(旧)"
        // 记录服务器发来的、不是普通内容的消息（音频除外），方便排查。
        // sessionResumptionUpdate 大约每秒一条且没有排查价值，不记录。
        val keys = msg.keys().asSequence()
            .filter { it !in QUIET_KEYS }
            .toList()
        if (keys.isNotEmpty()) log("$tag 收到 ${keys.joinToString()}：${LogStore.clip(raw, 300)}")

        // 文字：当前连接和正在退役的连接都接收
        msg.optJSONObject("serverContent")?.let { content ->
            content.optJSONObject("inputTranscription")?.optString("text")
                ?.takeIf { it.isNotEmpty() }?.let {
                    log("$tag 原文：${LogStore.clip(it)}")
                    listener.onInput(it)
                }
            content.optJSONObject("outputTranscription")?.optString("text")
                ?.takeIf { it.isNotEmpty() }?.let {
                    log("$tag 译文：${LogStore.clip(it)}")
                    listener.onOutput(it)
                }
            if (content.optBoolean("turnComplete")) {
                log("$tag turnComplete")
                listener.onTurnComplete()
            }
        }
        if (!isCurrent) return
        msg.optJSONObject("sessionResumptionUpdate")?.let { update ->
            val handle = update.optString("newHandle")
            if (update.optBoolean("resumable") && handle.isNotEmpty()) resumeHandle = handle
        }
        if (msg.has("setupComplete")) {
            if (resumingWith != null) log("#$gen 已接上之前的会话（保留上下文）")
            // 失败次数不在这里清零：连接活过 30 秒才清零（见 onDisconnected），
            // 否则“初始化成功后马上被断开”会每半秒重连一次、永不停止
            connectedAt = SystemClock.elapsedRealtime()
            ready = true
            listener.onStatus(tr(R.string.status_listening_auto))
        }
        if (msg.has("goAway")) rotate()
        msg.optJSONObject("error")?.let {
            listener.onStatus(tr(R.string.status_server_note, it.optString("message")))
        }
    }

    override fun sendAudio(pcm: ByteArray) {
        val socket = ws
        if (socket == null || !ready || stopped) {
            // 重连、换连接期间先存着，连上后补发
            if (!stopped) backlog.addPending(pcm)
            return
        }
        if (SystemClock.elapsedRealtime() - connectedAt > ROTATE_AFTER_MS) {
            backlog.addPending(pcm)
            rotate()
            return
        }
        if (socket !== uplinkSocket) {
            uplinkSocket = socket
            uplink.reset(opus = false)
        }
        if (!uplink.send(socket, pcm)) {
            // 这条连接发不动了：断开，onFailure 里重连（不算失败）
            uplinkReconnect = true
            socket.cancel()
        }
    }

    private fun frame(chunk: ByteArray): String {
        val b64 = Base64.encodeToString(chunk, Base64.NO_WRAP)
        return "{\"realtimeInput\":{\"audio\":{\"data\":\"$b64\",\"mimeType\":\"audio/pcm;rate=16000\"}}}"
    }

    private fun log(message: String) {
        LogStore.log("同传", message)
    }

    /** 开新连接；旧连接停止发音频，保留几秒把剩下的译文收完再关。 */
    @Synchronized
    private fun rotate() {
        if (stopped || !ready) return
        log("换新连接（连接时长到期或收到 goAway），旧连接 #$generation 保留 ${RETIRE_GRACE_MS / 1000} 秒")
        val old = ws
        // 告诉旧连接音频结束，让它把正在说的半句译完发回来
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

        // 带着续接句柄的连接没初始化成功（句柄过期或被拒）：扔掉句柄，马上按新会话重连，不算失败
        val failedHandle = resumingWith
        if (!wasReady && failedHandle != null) {
            if (resumeHandle == failedHandle) resumeHandle = null
            resumingWith = null
            log("续接之前的会话失败（$why），改为开始新会话")
            schedule(300) { connect() }
            return
        }

        // 带了语言提示被拒绝：先去掉提示再试，翻译本身不依赖它
        if (!wasReady && useLangHint && looksLikeBadSetup(why)) {
            useLangHint = false
            log("设置被拒绝（$why），去掉语言提示重试")
            listener.onStatus(tr(R.string.status_retry_setup))
            schedule(300) { connect() }
            return
        }

        // 会话续接的设置被拒绝：去掉再试
        if (!wasReady && useResumption && looksLikeBadSetup(why)) {
            useResumption = false
            log("设置被拒绝（$why），去掉会话续接设置重试")
            listener.onStatus(tr(R.string.status_retry_setup))
            schedule(300) { connect() }
            return
        }

        // 还没初始化成功就被拒绝：可能是设置消息格式不对，换另一种写法试一次
        if (!wasReady && !triedOtherLayout && looksLikeBadSetup(why)) {
            triedOtherLayout = true
            setupLayout = 1 - setupLayout
            log("设置被拒绝（$why），换设置写法 $setupLayout 重试")
            listener.onStatus(tr(R.string.status_retry_setup))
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
        val requeued = backlog.requeueSent()
        listener.onStatus(tr(R.string.status_reconnecting, why))
        val delay = if (failures <= 1) 500L else minOf(15_000L, 1000L shl failures)
        log(
            "断开（code=$code，$why），$delay 毫秒后重连，连续失败 $failures 次，" +
                "重发 ${requeued / 10.0} 秒音频"
        )
        schedule(delay) { connect() }
    }

    private fun looksLikeBadSetup(reason: String): Boolean {
        val r = reason.lowercase()
        return r.contains("unknown name") || r.contains("invalid json") ||
            r.contains("cannot find field") || r.contains("invalid argument")
    }

    /** 重试也没用的错误：立刻停止。 */
    private fun isFatal(code: Int, reason: String): Boolean {
        val r = reason.lowercase()
        return TlsCheck.isCertError(reason) ||
            code == 400 || code == 401 || code == 402 || code == 403 || code == 404 ||
            isBilling(r) ||
            r.contains("api key") || r.contains("api_key") || r.contains("permission") ||
            r.contains("not found") || r.contains("not supported") ||
            r.contains("unknown name") || r.contains("invalid json")
    }

    private fun isBilling(r: String): Boolean =
        r.contains("prepayment") || r.contains("credits") || r.contains("billing") ||
            r.contains("payment")

    /** 把服务器的英文错误换成看得懂的中文说明。 */
    private fun friendlyError(code: Int, reason: String): String {
        val r = reason.lowercase()
        return when {
            TlsCheck.isCertError(reason) -> TlsCheck.friendly()
            code == 402 || isBilling(r) ->
                tr(R.string.gemini_err_billing)
            code == 401 || r.contains("api key") || r.contains("api_key") ->
                tr(R.string.gemini_err_key)
            code == 403 || r.contains("permission") ->
                tr(R.string.gemini_err_perm, reason)
            code == 429 || r.contains("quota") || r.contains("resource_exhausted") || r.contains("resource exhausted") ->
                tr(R.string.gemini_err_quota)
            code == 404 || r.contains("not found") ->
                tr(R.string.gemini_err_model, reason)
            else -> tr(R.string.gemini_err_other, reason)
        }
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
        synchronized(this) {
            generation++
            retiringGeneration = -1
        }
        ws?.closeThenCancel("stop")
        ws = null
        retiringWs?.closeThenCancel("stop")
        retiringWs = null
        backlog.clear()
        scheduler.shutdownNow()
        http.dispatcher.executorService.shutdown()
    }

    companion object {
        const val MODEL = "gemini-3.5-live-translate-preview"
        private const val HOST = "generativelanguage.googleapis.com"
        private const val WS_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key="
        private const val ROTATE_AFTER_MS = 9 * 60 * 1000L
        private const val RETIRE_GRACE_MS = 4000L
        private const val SETUP_TIMEOUT_MS = 15_000L
        private const val MAX_FAILURES = 6
        private const val AUDIO_STREAM_END = "{\"realtimeInput\":{\"audioStreamEnd\":true}}"
        /** 不需要记进日志的消息类型。 */
        private val QUIET_KEYS = setOf("serverContent", "usageMetadata", "sessionResumptionUpdate")
    }
}
