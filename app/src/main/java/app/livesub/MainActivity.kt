package app.livesub

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.AppOpsManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var keyEdit: EditText
    private lateinit var modeSpinner: Spinner
    private lateinit var sourceSpinner: Spinner
    private lateinit var langSpinner: Spinner
    private lateinit var sizeSpinner: Spinner
    private lateinit var originalCheck: CheckBox
    private lateinit var statusText: TextView
    private var overlayCheckSkipped = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        keyEdit = findViewById(R.id.apiKey)
        modeSpinner = findViewById(R.id.mode)
        sourceSpinner = findViewById(R.id.sourceLang)
        langSpinner = findViewById(R.id.targetLang)
        sizeSpinner = findViewById(R.id.textSize)
        originalCheck = findViewById(R.id.showOriginal)
        statusText = findViewById(R.id.status)

        modeSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, Prefs.MODE_LABELS
        )
        sourceSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, Prefs.SOURCE_LABELS
        )
        langSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, Prefs.LANG_LABELS
        )
        sizeSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, Prefs.SIZE_LABELS
        )

        val prefs = Prefs(this)
        keyEdit.setText(prefs.apiKey)
        modeSpinner.setSelection(prefs.modeIndex.coerceIn(Prefs.MODE_LABELS.indices))
        sourceSpinner.setSelection(prefs.sourceIndex.coerceIn(Prefs.SOURCE_CODES.indices))
        updateModeViews(prefs.modeIndex)
        modeSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                updateModeViews(pos)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        langSpinner.setSelection(prefs.langIndex.coerceIn(Prefs.LANG_CODES.indices))
        sizeSpinner.setSelection(prefs.sizeIndex.coerceIn(Prefs.SIZES.indices))
        originalCheck.isChecked = prefs.showOriginal

        findViewById<Button>(R.id.startBtn).setOnClickListener { onStartClicked() }
        findViewById<Button>(R.id.stopBtn).setOnClickListener {
            stopService(Intent(this, CaptureService::class.java))
            statusText.postDelayed({ refreshStatus() }, 300)
        }
        findViewById<Button>(R.id.overlayBtn).setOnClickListener { openOverlaySettings() }
        findViewById<Button>(R.id.appSettingsBtn).setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onPause() {
        super.onPause()
        savePrefs()
    }

    private fun refreshStatus() {
        val err = CaptureService.lastError
        statusText.text = when {
            CaptureService.running -> "状态：运行中"
            err != null -> "状态：已停止。上次错误：$err"
            else -> "状态：未运行"
        }
    }

    /** 标准模式自动识别语言，只有快速模式需要选源语言。 */
    private fun updateModeViews(mode: Int) {
        val fast = mode == 1
        val visibility = if (fast) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.sourceLabel).visibility = visibility
        sourceSpinner.visibility = visibility
        findViewById<TextView>(R.id.modeHint).setText(
            if (fast) R.string.hint_fast else R.string.hint_standard
        )
    }

    private fun savePrefs() {
        val prefs = Prefs(this)
        prefs.apiKey = keyEdit.text.toString().trim()
        prefs.modeIndex = modeSpinner.selectedItemPosition
        prefs.sourceIndex = sourceSpinner.selectedItemPosition
        prefs.langIndex = langSpinner.selectedItemPosition
        prefs.sizeIndex = sizeSpinner.selectedItemPosition
        prefs.showOriginal = originalCheck.isChecked
    }

    private fun onStartClicked() {
        savePrefs()
        if (Prefs(this).apiKey.isEmpty()) {
            toast("请先填写 Gemini API Key")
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
        statusText.text = "状态：运行中，现在可以切到视频 App 了"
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

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    companion object {
        private const val REQ_PERMISSIONS = 1
        private const val REQ_PROJECTION = 2
    }
}
