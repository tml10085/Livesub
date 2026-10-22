package app.livesub

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.AppOpsManager
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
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
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var keyEdit: EditText
    private lateinit var showKey: TextView
    private lateinit var modeGroup: RadioGroup
    private lateinit var sourceRow: View
    private lateinit var sourceSpinner: Spinner
    private lateinit var langSpinner: Spinner
    private lateinit var sizeSpinner: Spinner
    private lateinit var opacitySpinner: Spinner
    private lateinit var originalSwitch: Switch
    private lateinit var logSwitch: Switch
    private lateinit var toggleBtn: Button
    private lateinit var statusPill: TextView
    private lateinit var statusDetail: TextView
    private lateinit var helpText: TextView
    private lateinit var helpToggle: TextView
    private var overlayCheckSkipped = false
    private var keyVisible = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        keyEdit = findViewById(R.id.apiKey)
        showKey = findViewById(R.id.showKey)
        modeGroup = findViewById(R.id.modeGroup)
        sourceRow = findViewById(R.id.sourceRow)
        sourceSpinner = findViewById(R.id.sourceLang)
        langSpinner = findViewById(R.id.targetLang)
        sizeSpinner = findViewById(R.id.textSize)
        opacitySpinner = findViewById(R.id.opacity)
        originalSwitch = findViewById(R.id.showOriginal)
        logSwitch = findViewById(R.id.saveLogs)
        toggleBtn = findViewById(R.id.toggleBtn)
        statusPill = findViewById(R.id.statusPill)
        statusDetail = findViewById(R.id.statusDetail)
        helpText = findViewById(R.id.helpText)
        helpToggle = findViewById(R.id.helpToggle)

        sourceSpinner.adapter = adapter(Prefs.SOURCE_LABELS)
        langSpinner.adapter = adapter(Prefs.LANG_LABELS)
        sizeSpinner.adapter = adapter(Prefs.SIZE_LABELS)
        opacitySpinner.adapter = adapter(Prefs.OPACITY_LABELS)

        val prefs = Prefs(this)
        keyEdit.setText(prefs.apiKey)
        modeGroup.check(if (prefs.fastMode) R.id.modeFast else R.id.modeStandard)
        sourceSpinner.setSelection(prefs.sourceIndex.coerceIn(Prefs.SOURCE_CODES.indices))
        langSpinner.setSelection(prefs.langIndex.coerceIn(Prefs.LANG_CODES.indices))
        sizeSpinner.setSelection(prefs.sizeIndex.coerceIn(Prefs.SIZES.indices))
        opacitySpinner.setSelection(prefs.opacityIndex.coerceIn(Prefs.OPACITIES.indices))
        originalSwitch.isChecked = prefs.showOriginal
        logSwitch.isChecked = prefs.saveLogs
        updateModeViews()

        modeGroup.setOnCheckedChangeListener { _, _ -> updateModeViews() }
        showKey.setOnClickListener { toggleKeyVisible() }
        findViewById<TextView>(R.id.getKey).setOnClickListener {
            openUrl("https://aistudio.google.com/apikey")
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
            helpToggle.text = if (show) "使用说明 ▴" else "使用说明 ▾"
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

    private fun adapter(items: Array<String>) =
        ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)

    private fun refreshStatus() {
        val running = CaptureService.running
        val err = CaptureService.lastError
        when {
            running -> {
                statusPill.text = "● 运行中"
                statusPill.setTextColor(getColor(R.color.success))
            }
            err != null -> {
                statusPill.text = "● 已停止"
                statusPill.setTextColor(getColor(R.color.danger))
            }
            else -> {
                statusPill.text = "○ 未运行"
                statusPill.setTextColor(getColor(R.color.text_secondary))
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

    /** 标准模式自动识别语言，只有快速模式需要选源语言。 */
    private fun updateModeViews() {
        val fast = modeGroup.checkedRadioButtonId == R.id.modeFast
        sourceRow.visibility = if (fast) View.VISIBLE else View.GONE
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
        val prefs = Prefs(this)
        prefs.apiKey = keyEdit.text.toString().trim()
        prefs.modeIndex = if (modeGroup.checkedRadioButtonId == R.id.modeFast) 1 else 0
        prefs.sourceIndex = sourceSpinner.selectedItemPosition
        prefs.langIndex = langSpinner.selectedItemPosition
        prefs.sizeIndex = sizeSpinner.selectedItemPosition
        prefs.opacityIndex = opacitySpinner.selectedItemPosition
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
        if (Prefs(this).apiKey.isEmpty()) {
            toast("请先填写 Gemini API Key")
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
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            // 强制“整个屏幕”模式，避免只录单个 App 时抓不到视频 App 的声音
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        startActivityForResult(intent, REQ_PROJECTION)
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
