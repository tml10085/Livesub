package app.livesub

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast

/**
 * 前台服务：捕获其他 App 播放的声音 → 发给翻译服务（Gemini / Qwen）→ 把译文显示在悬浮字幕上。
 */
class CaptureService : Service(), Translator.Listener {

    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var record: AudioRecord? = null
    private var captureThread: Thread? = null
    @Volatile private var capturing = false
    /** 测试录音（设置里打开时才有）。只在录音线程上写。 */
    private var recorder: WavRecorder? = null
    @Volatile private var translator: Translator? = null
    private var overlay: SubtitleOverlay? = null
    private val translated = LineBuffer()
    private var source = LineBuffer()
    /** “正在说”的原文（混合模式）。 */
    /** 只用 Gemini。 */
    private var geminiOnly = false

    /** 原文跟着译文一起换行（通义千问的几种方式）。 */
    private var pairedLines = false
    private var liveText = ""
    private var liveTranslation = ""
    private var liveDone = false
    private val clearLive = Runnable {
        liveText = ""
        liveTranslation = ""
        overlay?.setLive("")
        overlay?.setLiveTranslation("")
    }
    private var stopping = false
    private var lastStatus = ""
    /** 建字幕条时的屏幕（宽x高@密度），变了就重建。 */
    private var overlayScreen = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            stopAll()
            return START_NOT_STICKY
        }
        if (running) stopResources()
        stopping = false
        startInForeground()

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<Intent>(EXTRA_DATA)
        }
        if (data == null) {
            fail("没有获得录屏授权")
            return START_NOT_STICKY
        }

        val prefs = Prefs(this)
        val provider = prefs.provider
        val qwen = provider == Prefs.PROVIDER_QWEN
        val split = provider == Prefs.PROVIDER_QWEN_SPLIT
        val local = provider == Prefs.PROVIDER_QWEN_LOCAL
        val geminiQwen = provider == Prefs.PROVIDER_GEMINI_QWEN
        geminiOnly = provider == Prefs.PROVIDER_GEMINI
        // 通义千问的原文和译文是一小句一小句成对到的：原文不自己按标点换行，跟着译文一起换
        pairedLines = qwen || split || local || geminiQwen
        source = LineBuffer(punctuationBreaks = !pairedLines)
        val sourceLabel = Prefs.SOURCE_LANG_LABELS[prefs.sourceLangIndex]
        LogStore.startSession(
            this, prefs.saveLogs, prefs.activeKeys,
            listOf(
                when {
                    geminiQwen -> "服务：Gemini + 通义千问 · 正式译文：${prefs.qwenModel} · 蓝字：${GeminiLiveClient.MODEL}" +
                        " · 地域：${prefs.qwenRegionLabel} · 源语言：$sourceLabel"
                    local -> "服务：通义千问 + 本地原文 · 翻译：${prefs.qwenModel} · 正在说：${prefs.localModel.name}（手机本地） · 临时译文：${LiveTranslator.MODEL}" +
                        " · 地域：${prefs.qwenRegionLabel} · 源语言：$sourceLabel"
                    split -> "服务：通义千问 + 实时原文 · 翻译：${prefs.qwenModel} · 正在说：${QwenAsrClient.ASR_MODEL} · 临时译文：${LiveTranslator.MODEL}" +
                        " · 地域：${prefs.qwenRegionLabel} · 源语言：$sourceLabel"
                    qwen -> "服务：通义千问 · 模型：${prefs.qwenModel} · 地域：${prefs.qwenRegionLabel}" +
                        " · 源语言：$sourceLabel（仅 Qwen3.5 生效）"
                    else -> "服务：Gemini · 模型：${GeminiLiveClient.MODEL} · 视频语言提示：$sourceLabel"
                },
                "目标语言：${prefs.langLabel} (${
                    when {
                        qwen || split || local || geminiQwen -> prefs.qwenLangCode
                        else -> prefs.langCode
                    }
                })",
                "字号 ${prefs.textSizeSp}sp · 背景不透明度 ${prefs.backgroundAlpha} · " +
                    "文字颜色 ${Prefs.TEXT_COLOR_LABELS[prefs.textColorIndex]} · 显示原文 ${prefs.showOriginal}",
            )
        )
        try {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val proj = mpm.getMediaProjection(resultCode, data)
                ?: throw IllegalStateException("无法获取录屏授权")
            proj.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    // 只响应当前这次的授权被系统收回
                    main.post { if (projection === proj) stopAll() }
                }
            }, main)
            projection = proj

            overlay = SubtitleOverlay(this, prefs) {
                stopAll()
            }.also {
                try {
                    it.show()
                } catch (e: Exception) {
                    throw IllegalStateException(
                        "无法显示悬浮字幕，请在系统设置里允许本 App“显示在其他应用的上层”" +
                            "（小米：应用设置 → 权限管理 → 其他权限 → 显示悬浮窗）"
                    )
                }
                lastStatus = if (qwen || split || local || geminiQwen) "正在连接阿里云…" else "正在连接 Gemini…"
                it.setStatus(lastStatus)
                overlayScreen = currentScreen()
            }
            translator = when {
                geminiQwen -> GeminiHybridClient(
                    prefs.apiKey, prefs.langCode, prefs.qwenKey, prefs.qwenModel, prefs.qwenRegionIndex,
                    prefs.qwenLangCode, prefs.sourceLangCode, this
                )
                local -> HybridClient(
                    prefs.qwenKey, prefs.qwenModel, prefs.qwenRegionIndex, prefs.qwenLangCode,
                    prefs.sourceLangCode, this, prefs.mtLangName
                ) { l ->
                    val model = prefs.localModel
                    if (model === LocalAsrModel.NEMOTRON) {
                        LocalAsrClient(this, prefs.sourceLangCode, l)
                    } else {
                        SenseVoiceAsrClient(this, model, prefs.sourceLangCode, l)
                    }
                }
                split -> HybridClient(
                    prefs.qwenKey, prefs.qwenModel, prefs.qwenRegionIndex, prefs.qwenLangCode,
                    prefs.sourceLangCode, this, prefs.mtLangName
                )
                qwen -> QwenLiveClient(
                    prefs.qwenKey, prefs.qwenModel, prefs.qwenRegionIndex, prefs.qwenLangCode,
                    prefs.sourceLangCode, this
                )
                else -> GeminiLiveClient(prefs.apiKey, prefs.langCode, prefs.sourceLangCode, this)
            }
            translator?.start()
            startCapture(proj)
            running = true
            lastError = null
            notifyState()
        } catch (e: Exception) {
            fail("启动失败：${e.message ?: e.javaClass.simpleName}")
        }
        return START_NOT_STICKY
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Livesub 字幕", NotificationManager.IMPORTANCE_LOW)
        )
        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, CaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openIntent = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Livesub 正在翻译")
            .setContentText("点“停止”结束翻译")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                    "停止", stopIntent
                ).build()
            )
            .build()

        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (Build.VERSION.SDK_INT >= 30) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        try {
            startForeground(NOTIFICATION_ID, notification, type)
        } catch (e: Exception) {
            startForeground(
                NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun startCapture(proj: MediaProjection) {
        val config = AudioPlaybackCaptureConfiguration.Builder(proj)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        var chosen: AudioRecord? = null
        var rate = 0
        for (r in intArrayOf(16000, 48000, 44100)) {
            try {
                val minBuf = AudioRecord.getMinBufferSize(
                    r, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                val candidate = AudioRecord.Builder()
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(r)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(maxOf(minBuf, r * 2))
                    .setAudioPlaybackCaptureConfig(config)
                    .build()
                if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                    chosen = candidate
                    rate = r
                    break
                }
                candidate.release()
            } catch (e: Exception) {
                // 换下一个采样率再试
            }
        }
        val audio = chosen ?: throw IllegalStateException("无法捕获系统声音")
        LogStore.log("audio", "开始捕获系统声音，采样率 $rate Hz")
        record = audio
        capturing = true
        val inRate = rate
        recorder = if (Prefs(this).recordAudio) WavRecorder.start(this) else null
        captureThread = Thread(Runnable { captureLoop(audio, inRate) }, "audio-capture").also {
            it.start()
        }
    }

    private fun captureLoop(audio: AudioRecord, inRate: Int) {
        val inChunk = inRate / 10                 // 100 ms
        val input = ShortArray(inChunk)
        val output = ShortArray(OUT_CHUNK)        // 100 ms @ 16 kHz
        val bytes = ByteArray(OUT_CHUNK * 2)
        try {
            audio.startRecording()
        } catch (e: Exception) {
            main.post { fail("录音启动失败：${e.message}") }
            return
        }
        // 每 10 秒记录一次声音电平：全是 0 说明没抓到声音（例如视频 App 禁止录音）
        var statChunks = 0
        var statSumRms = 0.0
        var statPeak = 0
        while (capturing) {
            var offset = 0
            while (offset < inChunk && capturing) {
                val n = audio.read(input, offset, inChunk - offset)
                if (n < 0) {
                    if (capturing) main.post { fail("读取声音失败（错误码 $n）") }
                    capturing = false
                    break
                }
                offset += n
            }
            if (!capturing) break
            resample(input, inChunk, output)
            var sumSq = 0.0
            for (i in 0 until OUT_CHUNK) {
                val s = output[i].toInt()
                bytes[2 * i] = (s and 0xFF).toByte()
                bytes[2 * i + 1] = ((s shr 8) and 0xFF).toByte()
                sumSq += s.toDouble() * s
                val a = if (s < 0) -s else s
                if (a > statPeak) statPeak = a
            }
            statSumRms += Math.sqrt(sumSq / OUT_CHUNK)
            statChunks++
            if (statChunks >= 100) {
                LogStore.log(
                    "audio",
                    "最近 10 秒：平均音量 ${(statSumRms / statChunks).toInt()}，峰值 $statPeak（满量程 32767）"
                )
                statChunks = 0
                statSumRms = 0.0
                statPeak = 0
            }
            translator?.sendAudio(bytes)
            recorder?.write(bytes)
        }
    }

    /** 简单的平均降采样到 16 kHz（48k→16k 是每 3 个点取平均）。 */
    private fun resample(input: ShortArray, inLen: Int, output: ShortArray) {
        if (inLen == output.size) {
            System.arraycopy(input, 0, output, 0, inLen)
            return
        }
        val ratio = inLen.toDouble() / output.size
        for (i in output.indices) {
            val start = (i * ratio).toInt()
            val end = minOf(inLen, ((i + 1) * ratio).toInt()).coerceAtLeast(start + 1)
            var sum = 0
            for (j in start until end) sum += input[j]
            output[i] = (sum / (end - start)).toShort()
        }
    }

    // ---- 翻译服务回调（在网络线程上，转到主线程更新界面）----

    override fun onStatus(text: String) {
        main.post {
            lastStatus = text
            overlay?.setStatus(text)
        }
    }

    override fun onInput(text: String) {
        main.post {
            source.add(text)
            overlay?.setOriginal(source.latest(120))
        }
    }

    override fun onOutput(text: String) {
        // 只用 Gemini 时：单独成段的语气词（“那个，”“嗯”）不显示，它们逐段直译出来只会让字幕更碎
        if (geminiOnly && FILLER.matches(text)) {
            LogStore.log("字幕", "不显示语气词：$text")
            return
        }
        main.post {
            // 正式译文到了，而“正在说”的那一段已经说完：蓝色两行讲的是同一句，马上收起，不再重复
            if (liveDone && liveText.isNotEmpty()) {
                main.removeCallbacks(clearLive)
                clearLive.run()
            }
            val ended = translated.sentenceEnded
            translated.add(text)
            // 译文这一句结束了：原文也到此为止，下一句一起换行，两者始终是同一句
            if (pairedLines && !ended && translated.sentenceEnded) source.endSentence()
            overlay?.setTranslation(translated.previous, translated.currentText)
        }
    }

    override fun onInputPreview(text: String) {
        main.post {
            source.setPreview(text)
            overlay?.setOriginal(source.latest(120))
        }
    }

    override fun onOutputPreview(text: String) {
        main.post {
            translated.setPreview(text)
            overlay?.setTranslation(translated.previous, translated.currentText)
        }
    }

    override fun onLive(text: String, done: Boolean) {
        main.post {
            main.removeCallbacks(clearLive)
            // 上一段已经说完、现在是新的一段：上一段的临时译文不再适用
            if (liveDone && liveTranslation.isNotEmpty()) {
                liveTranslation = ""
                overlay?.setLiveTranslation("")
            }
            liveDone = done
            liveText = text
            overlay?.setLive(text)
            // 说完的一段再留几秒就收起：它的译文这时通常已经成对显示在上面了
            if (done && text.isNotEmpty()) main.postDelayed(clearLive, LIVE_LINGER_MS)
        }
    }

    override fun onLiveTranslation(text: String) {
        main.post {
            // “正在说”已经收起了：迟到的临时译文不再显示
            if (liveText.isEmpty() && text.isNotEmpty()) return@post
            liveTranslation = text
            overlay?.setLiveTranslation(text)
        }
    }

    override fun onTurnComplete() {
        main.post {
            translated.endSentence()
            source.endSentence()
            overlay?.setTranslation(translated.previous, translated.currentText)
        }
    }

    override fun onFatal(message: String) {
        main.post { fail(message) }
    }

    // ---- 停止与清理 ----

    private fun fail(message: String) {
        LogStore.log("error", message)
        lastError = message
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        stopAll()
    }

    private fun stopResources() {
        capturing = false
        record?.let {
            try {
                it.stop()
            } catch (e: Exception) {
                // 忽略
            }
        }
        captureThread?.join(500)
        captureThread = null
        recorder?.close()
        recorder = null
        record?.release()
        record = null

        translator?.stop()
        translator = null

        overlay?.hide()
        overlay = null

        val p = projection
        projection = null
        try {
            p?.stop()
        } catch (e: Exception) {
            // 忽略
        }

        translated.clear()
        source.clear()
        main.removeCallbacks(clearLive)
        liveText = ""
        liveTranslation = ""
        liveDone = false
        // 启动途中失败（running 还没变成 true）也要结束日志会话；没开始的会话调用它不会写任何东西
        LogStore.endSession(lastError?.let { "出错：$it" } ?: "用户停止")
        running = false
        notifyState()
    }

    private fun notifyState() {
        main.post { stateListener?.invoke() }
    }

    private fun stopAll() {
        if (stopping) return
        stopping = true
        stopResources()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun currentScreen(): String {
        val m = resources.displayMetrics
        return "${m.widthPixels}x${m.heightPixels}@${m.densityDpi}"
    }

    /**
     * 旋转、折叠、展开或显示大小改变时，按新屏幕重新建一个字幕条：
     * 尺寸、字号按新的屏幕密度重算，位置和大小用这块屏幕上次保存的那一份。
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val old = overlay ?: return
        val screen = currentScreen()
        if (screen == overlayScreen) return
        LogStore.log("overlay", "屏幕变化 $overlayScreen → $screen，重建字幕条")
        overlayScreen = screen
        old.hide()
        val fresh = SubtitleOverlay(this, Prefs(this)) { stopAll() }
        try {
            fresh.show()
        } catch (e: Exception) {
            LogStore.log("overlay", "重建字幕条失败：${e.message}")
            fail("无法显示悬浮字幕：${e.message}")
            return
        }
        fresh.setStatus(lastStatus)
        fresh.setOriginal(source.latest(120))
        fresh.setLive(liveText)
        fresh.setLiveTranslation(liveTranslation)
        if (translated.previous.isNotEmpty() || translated.currentText.isNotEmpty()) {
            fresh.setTranslation(translated.previous, translated.currentText)
        }
        overlay = fresh
    }

    override fun onDestroy() {
        if (!stopping) {
            stopping = true
            stopResources()
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "app.livesub.STOP"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"
        private const val CHANNEL_ID = "livesub"
        private const val LIVE_LINGER_MS = 4000L
        /**
         * 只有语气词的一段译文：“嗯”“呃”，或者带逗号、句号的“那个，”。
         * 不带标点的“那个”“这个”可能是半句话（后面接“问题”），不算。
         */
        private val FILLER = Regex("^\\s*(?:(?:嗯+|呃+|额+|唔+)[\\s，,。.…~～]*|(?:那个|这个)\\s*[，,。.…]+\\s*)$")
        private const val NOTIFICATION_ID = 1
        private const val OUT_CHUNK = 1600

        @Volatile var running = false
        @Volatile var lastError: String? = null

        /** 主界面在前台时设置，服务开始/停止时在主线程回调，用来刷新按钮和状态。 */
        var stateListener: (() -> Unit)? = null
    }
}
