package app.livesub

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.AppOpsManager
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Process
import android.provider.MediaStore
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var keyEdit: EditText
    private lateinit var showKey: TextView
    private lateinit var langSpinner: Spinner
    private lateinit var sizeSpinner: Spinner
    private lateinit var opacitySpinner: Spinner
    private lateinit var colorSpinner: Spinner
    private lateinit var providerSpinner: Spinner
    private lateinit var regionSpinner: Spinner
    private lateinit var modelSpinner: Spinner
    private lateinit var sourceSpinner: Spinner
    private lateinit var qwenModelRow: View
    private lateinit var sourceLangRow: View
    private lateinit var qwenOptions: View
    private lateinit var keyLabel: TextView
    private lateinit var providerHint: TextView
    private lateinit var originalSwitch: Switch
    private lateinit var logSwitch: Switch
    private lateinit var toggleBtn: Button
    private lateinit var statusPill: TextView
    private lateinit var statusDetail: TextView
    private lateinit var helpText: TextView
    private lateinit var helpToggle: TextView
    private lateinit var summary: TextView
    private lateinit var previewBubble: View
    private lateinit var previewOriginal: TextView
    private lateinit var previewTranslation: TextView
    private var overlayCheckSkipped = false
    private var keyVisible = false
    /** 输入框里现在显示的是哪个服务商的 Key。 */
    private var shownProvider = Prefs.PROVIDER_GEMINI

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        keyEdit = findViewById(R.id.apiKey)
        showKey = findViewById(R.id.showKey)
        langSpinner = findViewById(R.id.targetLang)
        sizeSpinner = findViewById(R.id.textSize)
        opacitySpinner = findViewById(R.id.opacity)
        colorSpinner = findViewById(R.id.textColor)
        providerSpinner = findViewById(R.id.provider)
        regionSpinner = findViewById(R.id.qwenRegion)
        modelSpinner = findViewById(R.id.qwenModel)
        sourceSpinner = findViewById(R.id.sourceLang)
        qwenModelRow = findViewById(R.id.qwenModelRow)
        sourceLangRow = findViewById(R.id.sourceLangRow)
        qwenOptions = findViewById(R.id.qwenOptions)
        keyLabel = findViewById(R.id.keyLabel)
        providerHint = findViewById(R.id.providerHint)
        originalSwitch = findViewById(R.id.showOriginal)
        logSwitch = findViewById(R.id.saveLogs)
        toggleBtn = findViewById(R.id.toggleBtn)
        statusPill = findViewById(R.id.statusPill)
        statusDetail = findViewById(R.id.statusDetail)
        helpText = findViewById(R.id.helpText)
        helpToggle = findViewById(R.id.helpToggle)
        summary = findViewById(R.id.summary)
        previewBubble = findViewById(R.id.previewBubble)
        previewOriginal = findViewById(R.id.previewOriginal)
        previewTranslation = findViewById(R.id.previewTranslation)

        langSpinner.adapter = adapter(Prefs.LANG_LABELS)
        sizeSpinner.adapter = adapter(Prefs.SIZE_LABELS)
        opacitySpinner.adapter = adapter(Prefs.BACKGROUND_LABELS)
        colorSpinner.adapter = adapter(Prefs.TEXT_COLOR_LABELS)
        providerSpinner.adapter = adapter(Prefs.PROVIDER_LABELS)
        regionSpinner.adapter = adapter(Prefs.QWEN_REGION_LABELS)
        modelSpinner.adapter = adapter(Prefs.QWEN_MODEL_LABELS)
        sourceSpinner.adapter = adapter(Prefs.SOURCE_LANG_LABELS)

        val prefs = Prefs(this)
        shownProvider = prefs.provider
        keyEdit.setText(prefs.activeKey)
        providerSpinner.setSelection(prefs.provider)
        regionSpinner.setSelection(prefs.qwenRegionIndex)
        modelSpinner.setSelection(prefs.qwenModelIndex)
        sourceSpinner.setSelection(prefs.sourceLangIndex)
        applyProviderUi(prefs.provider)
        providerSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                switchProvider(position)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        langSpinner.setSelection(prefs.langIndex.coerceIn(Prefs.LANG_CODES.indices))
        sizeSpinner.setSelection(prefs.sizeIndex.coerceIn(Prefs.SIZES.indices))
        opacitySpinner.setSelection(prefs.backgroundIndex)
        colorSpinner.setSelection(prefs.textColorIndex)
        originalSwitch.isChecked = prefs.showOriginal
        logSwitch.isChecked = prefs.saveLogs

        // 改任何一项都马上刷新摘要和字幕预览
        val onChange = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                refreshSummary()
                refreshPreview()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        for (s in listOf(langSpinner, sourceSpinner, modelSpinner, sizeSpinner, opacitySpinner, colorSpinner)) {
            s.onItemSelectedListener = onChange
        }
        originalSwitch.setOnCheckedChangeListener { _, _ -> refreshPreview() }
        refreshSummary()
        refreshPreview()

        showKey.setOnClickListener { toggleKeyVisible() }
        findViewById<TextView>(R.id.getKey).setOnClickListener {
            openUrl(
                when {
                    !Prefs.usesQwenKey(shownProvider) -> "https://aistudio.google.com/apikey"
                    regionSpinner.selectedItemPosition == 0 -> "https://bailian.console.aliyun.com/"
                    else -> "https://modelstudio.console.alibabacloud.com/"
                }
            )
        }
        toggleBtn.setOnClickListener {
            if (CaptureService.running) {
                stopService(Intent(this, CaptureService::class.java))
            } else {
                onStartClicked()
            }
        }
        findViewById<TextView>(R.id.resetOverlay).setOnClickListener {
            Prefs(this).resetOverlayGeometry()
            toast(
                if (CaptureService.running) "已还原，下次开始翻译时生效" else "已还原字幕条大小和位置"
            )
        }
        findViewById<TextView>(R.id.exportLog).setOnClickListener { exportLatestLog() }
        findViewById<TextView>(R.id.overlayBtn).setOnClickListener { openOverlaySettings() }
        findViewById<TextView>(R.id.appSettingsBtn).setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        }
        helpToggle.setOnClickListener {
            val show = helpText.visibility != View.VISIBLE
            helpText.visibility = if (show) View.VISIBLE else View.GONE
        }
    }

    override fun onResume() {
        super.onResume()
        CaptureService.stateListener = { refreshStatus() }
        refreshStatus()
    }

    override fun onPause() {
        super.onPause()
        CaptureService.stateListener = null
        savePrefs()
    }

    /** 换服务商：先把输入框里的 Key 存到原来的服务商名下，再显示新服务商的 Key。 */
    private fun switchProvider(provider: Int) {
        if (provider == shownProvider) return
        storeShownKey()
        shownProvider = provider
        val prefs = Prefs(this)
        prefs.provider = provider
        keyEdit.setText(prefs.activeKey)
        applyProviderUi(provider)
        refreshSummary()
    }

    private fun storeShownKey() {
        val prefs = Prefs(this)
        val key = keyEdit.text.toString().trim()
        if (Prefs.usesQwenKey(shownProvider)) prefs.qwenKey = key else prefs.apiKey = key
    }

    private fun applyProviderUi(provider: Int) {
        val qwen = Prefs.usesQwenKey(provider)
        val split = provider == Prefs.PROVIDER_QWEN_SPLIT
        qwenOptions.visibility = if (qwen) View.VISIBLE else View.GONE
        // 快速字幕用固定的识别和翻译模型，不用选
        qwenModelRow.visibility = if (split) View.GONE else View.VISIBLE
        sourceLangRow.visibility = if (qwen) View.VISIBLE else View.GONE
        keyLabel.text = if (qwen) "通义千问 API Key（阿里云百炼）" else "Gemini API Key"
        keyEdit.hint = if (qwen) "粘贴以 sk- 开头的 Key" else "粘贴以 AIza 开头的 Key"
        providerHint.setText(
            when {
                split -> R.string.hint_split
                qwen -> R.string.hint_qwen
                else -> R.string.hint_standard
            }
        )
    }

    private fun adapter(items: Array<String>) =
        ArrayAdapter(this, R.layout.item_spinner, items).apply {
            setDropDownViewResource(R.layout.item_spinner_dropdown)
        }

    /** 开始按钮上方的一行：当前会用什么服务、从什么语言翻译成什么语言。 */
    private fun refreshSummary() {
        val service = when (shownProvider) {
            Prefs.PROVIDER_QWEN_SPLIT -> "阿里快速字幕"
            Prefs.PROVIDER_QWEN -> "通义千问 " + Prefs.QWEN_MODEL_LABELS[modelSpinner.selectedItemPosition.coerceIn(Prefs.QWEN_MODEL_LABELS.indices)]
                .substringBefore("（")
            else -> "Gemini"
        }
        // 只有快速字幕和 Qwen3.5 能指定视频语言，其余总是自动识别
        val sourceIndex = sourceSpinner.selectedItemPosition.coerceIn(Prefs.SOURCE_LANG_LABELS.indices)
        val source = if (Prefs.usesQwenKey(shownProvider)) Prefs.SOURCE_LANG_LABELS[sourceIndex] else "自动识别"
        val target = Prefs.LANG_LABELS[langSpinner.selectedItemPosition.coerceIn(Prefs.LANG_LABELS.indices)]
        summary.text = "$service · $source → $target"
    }

    /** 按当前选的字号、背景、颜色刷新字幕预览。 */
    private fun refreshPreview() {
        val alpha = Prefs.BACKGROUNDS[opacitySpinner.selectedItemPosition.coerceIn(Prefs.BACKGROUNDS.indices)]
        val size = Prefs.SIZES[sizeSpinner.selectedItemPosition.coerceIn(Prefs.SIZES.indices)]
        val color = Prefs.TEXT_COLORS[colorSpinner.selectedItemPosition.coerceIn(Prefs.TEXT_COLORS.indices)]
        val transparent = alpha < 0x80
        previewBubble.background = SubtitleOverlay.barBackground(alpha, resources.displayMetrics.density)
        previewTranslation.setTextColor(color)
        previewTranslation.textSize = size
        previewTranslation.setShadowLayer(if (transparent) 6f else 4f, 0f, 1f, Color.BLACK)
        previewOriginal.textSize = size * 0.68f
        previewOriginal.setShadowLayer(if (transparent) 6f else 0f, 0f, 1f, Color.BLACK)
        previewOriginal.visibility = if (originalSwitch.isChecked) View.VISIBLE else View.GONE
    }

    private fun refreshStatus() {
        val running = CaptureService.running
        val err = CaptureService.lastError
        when {
            running -> {
                statusPill.text = "● 运行中"
                statusPill.setTextColor(getColor(R.color.success))
                statusPill.backgroundTintList = ColorStateList.valueOf(getColor(R.color.success_soft))
            }
            err != null -> {
                statusPill.text = "● 已停止"
                statusPill.setTextColor(getColor(R.color.danger))
                statusPill.backgroundTintList = ColorStateList.valueOf(getColor(R.color.danger_soft))
            }
            else -> {
                statusPill.text = "未运行"
                statusPill.setTextColor(getColor(R.color.text_secondary))
                statusPill.backgroundTintList = ColorStateList.valueOf(getColor(R.color.field))
            }
        }
        if (!running && err != null) {
            statusDetail.text = "上次错误：$err"
            statusDetail.visibility = View.VISIBLE
        } else {
            statusDetail.visibility = View.GONE
        }
        toggleBtn.text = if (running) "停止翻译" else "开始翻译"
        toggleBtn.setBackgroundResource(
            if (running) R.drawable.bg_button_danger else R.drawable.bg_button_primary
        )
    }

    private fun toggleKeyVisible() {
        keyVisible = !keyVisible
        keyEdit.inputType = InputType.TYPE_CLASS_TEXT or if (keyVisible) {
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        } else {
            InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        keyEdit.setSelection(keyEdit.text.length)
        showKey.text = if (keyVisible) "隐藏" else "显示"
    }

    private fun savePrefs() {
        storeShownKey()
        val prefs = Prefs(this)
        prefs.provider = shownProvider
        prefs.qwenRegionIndex = regionSpinner.selectedItemPosition
        prefs.qwenModelIndex = modelSpinner.selectedItemPosition
        prefs.sourceLangIndex = sourceSpinner.selectedItemPosition
        prefs.langIndex = langSpinner.selectedItemPosition
        prefs.sizeIndex = sizeSpinner.selectedItemPosition
        prefs.backgroundIndex = opacitySpinner.selectedItemPosition
        prefs.textColorIndex = colorSpinner.selectedItemPosition
        prefs.showOriginal = originalSwitch.isChecked
        prefs.saveLogs = logSwitch.isChecked
    }

    /**
     * 把最近一次日志复制到“下载/Livesub”文件夹（安卓 10 起不需要存储权限），
     * 然后弹出分享菜单，方便直接发出去。
     */
    private fun exportLatestLog() {
        LogStore.flushBlocking()
        val file = LogStore.latestFile(this)
        if (file == null) {
            toast("还没有日志：打开“保存运行日志”后开始翻译一次")
            return
        }
        try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Livesub")
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("无法创建文件")
            contentResolver.openOutputStream(uri).use { out ->
                requireNotNull(out) { "无法写入文件" }
                file.inputStream().use { it.copyTo(out) }
            }
            toast("已保存到：下载/Livesub/${file.name}")
            val share = Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(share, "发送日志"))
        } catch (e: Exception) {
            toast("导出失败：${e.message}")
        }
    }

    private fun onStartClicked() {
        savePrefs()
        if (Prefs(this).activeKey.isEmpty()) {
            toast(
                if (Prefs.usesQwenKey(shownProvider)) "请先填写通义千问 API Key" else "请先填写 Gemini API Key"
            )
            keyEdit.requestFocus()
            return
        }
        if (!canShowOverlay() && !overlayCheckSkipped) {
            AlertDialog.Builder(this)
                .setTitle("悬浮窗权限")
                .setMessage(
                    "系统显示本 App 还没有“显示在其他应用的上层”权限。\n\n" +
                        "如果你已经打开了开关，可能是系统还没刷新，点“仍然开始”即可；" +
                        "真没打开的话，点“去设置”。"
                )
                .setPositiveButton("仍然开始") { _, _ ->
                    overlayCheckSkipped = true
                    onStartClicked()
                }
                .setNegativeButton("去设置") { _, _ -> openOverlaySettings() }
                .show()
            return
        }
        val needed = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed += Manifest.permission.RECORD_AUDIO
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), REQ_PERMISSIONS)
        } else {
            requestProjection()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMISSIONS) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            requestProjection()
        } else {
            toast("需要“录音”权限才能捕获视频声音")
        }
    }

    private fun requestProjection() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        // 不限制共享范围：安卓 14 起可以选“整个屏幕”或“一个应用”，由用户决定
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJECTION)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PROJECTION) return
        if (resultCode != RESULT_OK || data == null) {
            toast("已取消录屏授权")
            return
        }
        CaptureService.lastError = null
        val intent = Intent(this, CaptureService::class.java)
            .putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
            .putExtra(CaptureService.EXTRA_DATA, data)
        startForegroundService(intent)
        toast("已开始，切到视频 App 播放即可")
    }

    /**
     * 小米等系统上，刚授权后 Settings.canDrawOverlays 有时仍返回 false，
     * 所以再用 AppOps 查一次，任一个说“允许”就算有权限。
     */
    private fun canShowOverlay(): Boolean {
        if (Settings.canDrawOverlays(this)) return true
        return try {
            val ops = getSystemService(AppOpsManager::class.java)
            @Suppress("DEPRECATION")
            val mode = ops.checkOpNoThrow(
                AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, Process.myUid(), packageName
            )
            mode == AppOpsManager.MODE_ALLOWED
        } catch (e: Exception) {
            false
        }
    }

    private fun openOverlaySettings() {
        startActivity(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
        )
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            toast("没有找到浏览器")
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    companion object {
        private const val REQ_PERMISSIONS = 1
        private const val REQ_PROJECTION = 2
    }
}
