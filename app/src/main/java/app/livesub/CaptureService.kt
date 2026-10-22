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
 * 前台服务：捕获其他 App 播放的声音 → 发给 Gemini → 把译文显示在悬浮字幕上。
 */
class CaptureService : Service(), GeminiLiveClient.Listener {

    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var record: AudioRecord? = null
    private var captureThread: Thread? = null
    @Volatile private var capturing = false
    @Volatile private var gemini: GeminiLiveClient? = null
    private var overlay: SubtitleOverlay? = null
    /** 快速模式时非空。 */
    private var fast: FastSubtitler? = null
    private val translated = LineBuffer()
    private val source = LineBuffer()
    private var stopping = false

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
        LogStore.startSession(
            this, prefs.saveLogs, prefs.apiKey,
            listOf(
                "模式：" + if (prefs.fastMode) "快速（识别 + 文字翻译）" else "标准（同声传译）",
                "源语言：" + if (prefs.fastMode) prefs.sourceName + " (" + prefs.sourceCode.ifEmpty { "自动" } + ")" else "自动",
                "目标语言：${prefs.langName} (${prefs.langCode})",
                "字号 ${prefs.textSizeSp}sp · 背景不透明度 ${prefs.backgroundAlpha} · 显示原文 ${prefs.showOriginal}",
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
                it.setStatus("正在连接 Gemini…")
            }
            gemini = if (prefs.fastMode) {
                val ov = overlay
                fast = FastSubtitler(
                    TextTranslator(prefs.apiKey, prefs.sourceName, prefs.langName),
                    object : FastSubtitler.Ui {
                        override fun showSource(text: String) {
                            ov?.setOriginal(text)
                        }

                        override fun showTranslation(text: String) {
                            ov?.setTranslation("", text)
                        }

                        override fun showStatus(text: String) {
                            ov?.setStatus(text)
                        }
                    }
                )
                GeminiLiveClient(
                    prefs.apiKey, GeminiLiveClient.Kind.TRANSCRIBE, prefs.sourceCode, this
                )
            } else {
                GeminiLiveClient(
                    prefs.apiKey, GeminiLiveClient.Kind.TRANSLATE, prefs.langCode, this
                )
            }
            // 快速模式：连续说话太久时，让识别连接主动定稿
            fast?.onForceFinalize = { gemini?.forceEndOfSpeech() }
            gemini?.start()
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
            gemini?.sendAudio(bytes)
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

    // ---- Gemini 回调（在网络线程上，转到主线程更新界面）----

    override fun onStatus(text: String) {
        main.post { overlay?.setStatus(text) }
    }

    override fun onInput(text: String) {
        main.post {
            val f = fast
            if (f != null) {
                f.onFinal(text)
            } else {
                source.add(text)
                overlay?.setOriginal(source.latest(60))
            }
        }
    }

    override fun onInterim(text: String) {
        main.post { fast?.onInterim(text) }
    }

    override fun onOutput(text: String) {
        main.post {
            translated.add(text)
            overlay?.setTranslation(translated.previous, translated.currentText)
        }
    }

    override fun onTurnComplete() {
        main.post {
            translated.commit()
            source.commit()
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
        record?.release()
        record = null

        gemini?.stop()
        gemini = null
        fast?.stop()
        fast = null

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

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlay?.relayout()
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
        private const val NOTIFICATION_ID = 1
        private const val OUT_CHUNK = 1600

        @Volatile var running = false
        @Volatile var lastError: String? = null

        /** 主界面在前台时设置，服务开始/停止时在主线程回调，用来刷新按钮和状态。 */
        var stateListener: (() -> Unit)? = null
    }
}
