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
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * 一个界面里有四页，同一时间只显示一页：
 * 首页（开始按钮、翻译方式、语言）和三个二级页面（翻译服务与 Key、字幕外观、权限与帮助）。
 * 翻译方式分两条路线：本地（模型在首页直接下载，不用 Key）和云端 AI（三种服务，要 Key）。
 */
class MainActivity : Activity() {

    private lateinit var pages: List<View>
    private var currentPage = PAGE_HOME

    // 首页
    private lateinit var statusPill: TextView
    private lateinit var statusDetail: TextView
    private lateinit var summary: TextView
    private lateinit var toggleBtn: Button
    private lateinit var routeLocal: View
    private lateinit var routeCloud: View
    private lateinit var localPanel: View
    private lateinit var cloudPanel: View
    private lateinit var fullLocalStatus: TextView
    private lateinit var fullLocalAction: TextView
    private lateinit var fullLocalDelete: TextView
    private lateinit var providerCards: List<View>
    private lateinit var sourceSpinner: Spinner
    private lateinit var langSpinner: Spinner
    private lateinit var providerHint: TextView
    private lateinit var navServiceValue: TextView
    private lateinit var navAppearanceValue: TextView
    private lateinit var navHelpValue: TextView

    // 翻译服务与 Key
    private lateinit var geminiKeyEdit: EditText
    private lateinit var qwenKeyEdit: EditText
    private lateinit var regionSpinner: Spinner
    private lateinit var modelSpinner: Spinner
    private lateinit var localModelSpinner: Spinner
    private lateinit var localModelStatus: TextView
    private lateinit var localModelAction: TextView
    private lateinit var localModelDelete: TextView

    // 字幕外观
    private lateinit var sizeSpinner: Spinner
    private lateinit var opacitySpinner: Spinner
    private lateinit var colorSpinner: Spinner
    private lateinit var originalSwitch: Switch
    private lateinit var preview: Preview

    // 权限与帮助
    private lateinit var permOverlayValue: TextView
    private lateinit var permAudioValue: TextView
    private lateinit var permNotifyValue: TextView
    private lateinit var logSwitch: Switch
    private lateinit var recordSwitch: Switch

    private var provider = Prefs.PROVIDER_GEMINI
    /** 上一次选的云端服务：从本地切回云端时用它。 */
    private var cloudProvider = Prefs.PROVIDER_GEMINI
    private var overlayCheckSkipped = false

    /** 字幕外观页里的字幕预览。 */
    private class Preview(root: View) {
        val bubble: View = root.findViewById(R.id.previewBubble)
        val original: TextView = root.findViewById(R.id.previewOriginal)
        val translation: TextView = root.findViewById(R.id.previewTranslation)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        pages = listOf(
            findViewById(R.id.pageHome), findViewById(R.id.pageService),
            findViewById(R.id.pageAppearance), findViewById(R.id.pageHelp),
        )
        statusPill = findViewById(R.id.statusPill)
        statusDetail = findViewById(R.id.statusDetail)
        summary = findViewById(R.id.summary)
        toggleBtn = findViewById(R.id.toggleBtn)
        routeLocal = findViewById(R.id.routeLocal)
        routeCloud = findViewById(R.id.routeCloud)
        localPanel = findViewById(R.id.localPanel)
        cloudPanel = findViewById(R.id.cloudPanel)
        fullLocalStatus = findViewById(R.id.fullLocalStatus)
        fullLocalAction = findViewById(R.id.fullLocalAction)
        fullLocalDelete = findViewById(R.id.fullLocalDelete)
        providerCards = listOf(
            findViewById(R.id.providerGemini), findViewById(R.id.providerGeminiQwen), findViewById(R.id.providerQwen),
        )
        sourceSpinner = findViewById(R.id.sourceLang)
        langSpinner = findViewById(R.id.targetLang)
        providerHint = findViewById(R.id.providerHint)
        navServiceValue = findViewById(R.id.navServiceValue)
        navAppearanceValue = findViewById(R.id.navAppearanceValue)
        navHelpValue = findViewById(R.id.navHelpValue)
        geminiKeyEdit = findViewById(R.id.geminiKey)
        qwenKeyEdit = findViewById(R.id.qwenKey)
        regionSpinner = findViewById(R.id.qwenRegion)
        modelSpinner = findViewById(R.id.qwenModel)
        localModelSpinner = findViewById(R.id.localModel)
        localModelStatus = findViewById(R.id.localModelStatus)
        localModelAction = findViewById(R.id.localModelAction)
        localModelDelete = findViewById(R.id.localModelDelete)
        sizeSpinner = findViewById(R.id.textSize)
        opacitySpinner = findViewById(R.id.opacity)
        colorSpinner = findViewById(R.id.textColor)
        originalSwitch = findViewById(R.id.showOriginal)
        preview = Preview(findViewById(R.id.previewPage))
        permOverlayValue = findViewById(R.id.permOverlayValue)
        permAudioValue = findViewById(R.id.permAudioValue)
        permNotifyValue = findViewById(R.id.permNotifyValue)
        logSwitch = findViewById(R.id.saveLogs)
        recordSwitch = findViewById(R.id.recordAudio)

        limitContentWidth()

        langSpinner.adapter = adapter(Prefs.LANG_LABELS)
        sourceSpinner.adapter = adapter(Prefs.SOURCE_LANG_LABELS)
        sizeSpinner.adapter = adapter(Prefs.SIZE_LABELS)
        opacitySpinner.adapter = adapter(Prefs.BACKGROUND_LABELS)
        colorSpinner.adapter = adapter(Prefs.TEXT_COLOR_LABELS)
        regionSpinner.adapter = adapter(Prefs.QWEN_REGION_LABELS)
        modelSpinner.adapter = adapter(Prefs.QWEN_MODEL_LABELS)
        localModelSpinner.adapter = adapter(LocalAsrModel.ALL.map { it.label }.toTypedArray())

        val prefs = Prefs(this)
        provider = prefs.provider
        cloudProvider = prefs.cloudProvider
        geminiKeyEdit.setText(prefs.apiKey)
        qwenKeyEdit.setText(prefs.qwenKey)
        regionSpinner.setSelection(prefs.qwenRegionIndex)
        modelSpinner.setSelection(prefs.qwenModelIndex)
        sourceSpinner.setSelection(prefs.sourceLangIndex)
        langSpinner.setSelection(prefs.langIndex.coerceIn(Prefs.LANG_CODES.indices))
        sizeSpinner.setSelection(prefs.sizeIndex.coerceIn(Prefs.SIZES.indices))
        opacitySpinner.setSelection(prefs.backgroundIndex)
        colorSpinner.setSelection(prefs.textColorIndex)
        originalSwitch.isChecked = prefs.showOriginal
        logSwitch.isChecked = prefs.saveLogs
        recordSwitch.isChecked = prefs.recordAudio
        localModelSpinner.setSelection(prefs.localModelIndex)

        // ---- 首页 ----
        routeLocal.setOnClickListener { selectProvider(Prefs.PROVIDER_LOCAL) }
        routeCloud.setOnClickListener { selectProvider(cloudProvider) }
        providerCards.forEachIndexed { index, card ->
            card.setOnClickListener { selectProvider(PROVIDER_OF_CARD[index]) }
        }
        fullLocalAction.setOnClickListener {
            if (ModelDownloader.running) ModelDownloader.cancel() else ModelDownloader.start(this, LocalAsrModel.FULL_LOCAL)
            refreshFullLocal()
        }
        fullLocalDelete.setOnClickListener {
            if (ModelDownloader.running) return@setOnClickListener
            val bytes = LocalAsrModel.FULL_LOCAL.sumOf { it.downloadedBytes(this) }
            AlertDialog.Builder(this)
                .setTitle("删除本地模型？")
                .setMessage(
                    "会释放约 ${ModelDownloader.mb(bytes)} MB 空间（识别模型 SenseVoice 和翻译模型 Hy-MT3）。" +
                        "之后要用本地翻译，或云端「通义千问」用 SenseVoice 识别原文，都需要重新下载。"
                )
                .setPositiveButton("删除") { _, _ ->
                    LocalAsrModel.FULL_LOCAL.forEach { it.delete(this) }
                    refreshLocalModel()
                    refreshHome()
                }
                .setNegativeButton("取消", null)
                .show()
        }
        toggleBtn.setOnClickListener {
            if (CaptureService.running) {
                stopService(Intent(this, CaptureService::class.java))
            } else {
                onStartClicked()
            }
        }
        findViewById<View>(R.id.navService).setOnClickListener { showPage(PAGE_SERVICE) }
        findViewById<View>(R.id.navAppearance).setOnClickListener { showPage(PAGE_APPEARANCE) }
        findViewById<View>(R.id.navHelp).setOnClickListener { showPage(PAGE_HELP) }
        for (id in intArrayOf(R.id.backService, R.id.backAppearance, R.id.backHelp)) {
            findViewById<View>(id).setOnClickListener { showPage(PAGE_HOME) }
        }

        // 改任何一项都马上刷新摘要和字幕预览
        val onChange = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                refreshHome()
                refreshPreview()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        for (s in listOf(langSpinner, sourceSpinner, modelSpinner)) {
            s.onItemSelectedListener = onChange
        }
        // 字幕外观：正在翻译时马上用到悬浮字幕上
        val onAppearance = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                refreshHome()
                refreshPreview()
                applyAppearance()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        for (s in listOf(sizeSpinner, opacitySpinner, colorSpinner)) {
            s.onItemSelectedListener = onAppearance
        }
        originalSwitch.setOnCheckedChangeListener { _, _ ->
            refreshHome()
            refreshPreview()
            applyAppearance()
        }

        // ---- 翻译服务与 Key ----
        setupKeyField(geminiKeyEdit, findViewById(R.id.showGeminiKey))
        setupKeyField(qwenKeyEdit, findViewById(R.id.showQwenKey))
        findViewById<View>(R.id.getGeminiKey).setOnClickListener { openUrl("https://aistudio.google.com/apikey") }
        findViewById<View>(R.id.getQwenKey).setOnClickListener {
            openUrl(
                if (regionSpinner.selectedItemPosition == 0) {
                    "https://bailian.console.aliyun.com/"
                } else {
                    "https://modelstudio.console.alibabacloud.com/"
                }
            )
        }

        localModelSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                refreshLocalModel()
                refreshHome()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        localModelAction.setOnClickListener {
            if (ModelDownloader.running) ModelDownloader.cancel() else ModelDownloader.start(this, selectedLocalModel())
            refreshLocalModel()
        }
        localModelDelete.setOnClickListener {
            if (ModelDownloader.running) return@setOnClickListener
            val model = selectedLocalModel()
            AlertDialog.Builder(this)
                .setTitle("删除 ${model.name}？")
                .setMessage("会释放约 ${ModelDownloader.mb(model.totalBytes)} MB 空间。之后要用它需要重新下载。")
                .setPositiveButton("删除") { _, _ ->
                    model.delete(this)
                    refreshLocalModel()
                    refreshHome()
                }
                .setNegativeButton("取消", null)
                .show()
        }

        // ---- 字幕外观 ----
        findViewById<View>(R.id.resetOverlay).setOnClickListener {
            Prefs(this).resetOverlayGeometry()
            toast(
                if (CaptureService.running) "已还原，下次开始翻译时生效" else "已还原字幕条大小和位置"
            )
        }

        // ---- 权限与帮助 ----
        findViewById<View>(R.id.permOverlay).setOnClickListener { openOverlaySettings() }
        findViewById<View>(R.id.permAudio).setOnClickListener {
            requestOrOpenSettings(Manifest.permission.RECORD_AUDIO)
        }
        findViewById<View>(R.id.permNotify).setOnClickListener {
            if (Build.VERSION.SDK_INT >= 33) {
                requestOrOpenSettings(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                openAppSettings()
            }
        }
        findViewById<View>(R.id.appSettingsBtn).setOnClickListener { openAppSettings() }
        findViewById<TextView>(R.id.appSettingsBtnValue).text = "去设置"
        findViewById<View>(R.id.exportLog).setOnClickListener { exportLatestLog() }
        findViewById<View>(R.id.exportRecording).setOnClickListener { exportLatestRecording() }

        applyProviderUi()
        refreshPreview()
        showPage(savedInstanceState?.getInt(STATE_PAGE, PAGE_HOME) ?: PAGE_HOME)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_PAGE, currentPage)
    }

    override fun onResume() {
        super.onResume()
        CaptureService.stateListener = { refreshStatus() }
        ModelDownloader.listener = {
            refreshLocalModel()
            refreshHome()
        }
        refreshLocalModel()
        refreshStatus()
        refreshPermissions()
        refreshHome()
    }

    override fun onPause() {
        super.onPause()
        CaptureService.stateListener = null
        ModelDownloader.listener = null
        savePrefs()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (currentPage != PAGE_HOME) {
            showPage(PAGE_HOME)
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    /**
     * 大屏（折叠屏展开、平板、横屏）上内容最宽 560dp 并居中，两边留白，
     * 不让卡片和按钮被拉得很长。屏幕大小变化时界面会重建，这里会重新计算。
     */
    private fun limitContentWidth() {
        val density = resources.displayMetrics.density
        val screenDp = resources.configuration.screenWidthDp
        val side = (maxOf(16f, (screenDp - MAX_CONTENT_DP) / 2f) * density).toInt()
        for (page in pages) {
            val content = (page as ViewGroup).getChildAt(0)
            content.setPadding(side, content.paddingTop, side, content.paddingBottom)
        }
    }

    private fun showPage(page: Int) {
        currentPage = page.coerceIn(pages.indices)
        pages.forEachIndexed { index, view ->
            view.visibility = if (index == currentPage) View.VISIBLE else View.GONE
        }
        if (currentPage == PAGE_HOME) {
            savePrefs()
            refreshHome()
        }
    }

    // ================= 首页 =================

    private fun selectProvider(p: Int) {
        provider = p
        if (p != Prefs.PROVIDER_LOCAL) cloudProvider = p
        applyProviderUi()
        refreshHome()
    }

    private fun applyProviderUi() {
        val local = provider == Prefs.PROVIDER_LOCAL
        routeLocal.isSelected = local
        routeCloud.isSelected = !local
        localPanel.visibility = if (local) View.VISIBLE else View.GONE
        cloudPanel.visibility = if (local) View.GONE else View.VISIBLE
        providerCards.forEachIndexed { index, card -> card.isSelected = PROVIDER_OF_CARD[index] == provider }
        providerHint.setText(
            when (provider) {
                Prefs.PROVIDER_LOCAL -> R.string.hint_full_local_lang
                Prefs.PROVIDER_QWEN_LOCAL -> R.string.hint_local
                Prefs.PROVIDER_GEMINI_QWEN -> R.string.hint_gemini_qwen
                else -> R.string.hint_standard
            }
        )
        // 本地路线不用 Key：首页不显示「翻译服务与 Key」入口
        val keyVisibility = if (local) View.GONE else View.VISIBLE
        findViewById<View>(R.id.navService).visibility = keyVisibility
        findViewById<View>(R.id.navServiceDivider).visibility = keyVisibility
        refreshFullLocal()
    }

    /** 本地路线的模型（识别 + 翻译）都下好了。 */
    private fun fullLocalReady() = LocalAsrModel.FULL_LOCAL.all { it.isReady(this) }

    /** 刷新首页本地路线的下载状态和按钮。 */
    private fun refreshFullLocal() {
        val models = LocalAsrModel.FULL_LOCAL
        val total = models.sumOf { it.totalBytes }
        val done = models.sumOf { it.downloadedBytes(this) }
        val ready = fullLocalReady()
        val current = ModelDownloader.model
        val ours = current != null && models.any { it === current }
        val busyOther = ModelDownloader.running && !ours
        val downloading = ModelDownloader.running && ours
        val error = if (ours) ModelDownloader.error else null
        val totalMb = ModelDownloader.mb(total)
        fullLocalStatus.setTextColor(getColor(R.color.text_primary))
        when {
            busyOther -> {
                fullLocalStatus.text = "另一个模型正在下载（${current?.name}），下完再下这个"
                fullLocalAction.text = ""
            }
            ModelDownloader.verifying && ours -> {
                fullLocalStatus.text = "正在核对文件…"
                fullLocalAction.text = "暂停"
            }
            downloading -> {
                fullLocalStatus.text =
                    "下载中：${ModelDownloader.mb(done)} / $totalMb MB（${done * 100 / total}%）" +
                        "\n请保持本页面打开，切到后台可能被系统暂停"
                fullLocalAction.text = "暂停"
            }
            ready -> {
                fullLocalStatus.text = "✓ 模型已下载（$totalMb MB），可以直接开始"
                fullLocalAction.text = ""
            }
            error != null -> {
                fullLocalStatus.text = "下载失败：$error"
                fullLocalStatus.setTextColor(getColor(R.color.danger))
                fullLocalAction.text = if (done > 0) "继续下载" else "重新下载"
            }
            done > 0 -> {
                fullLocalStatus.text = "已暂停：${ModelDownloader.mb(done)} / $totalMb MB"
                fullLocalAction.text = "继续下载"
            }
            else -> {
                fullLocalStatus.text = "还没下载模型（约 $totalMb MB，请连 Wi-Fi）"
                fullLocalAction.text = "下载"
            }
        }
        fullLocalAction.visibility = if (fullLocalAction.text.isEmpty()) View.GONE else View.VISIBLE
        fullLocalDelete.visibility =
            if (!ModelDownloader.running && (ready || done > 0)) View.VISIBLE else View.GONE
    }

    /** 当前翻译方式还缺哪个 Key：null = 都填了。 */
    private fun missingKey(): EditText? = when {
        Prefs.usesGeminiKey(provider) && geminiKeyEdit.text.isBlank() -> geminiKeyEdit
        Prefs.usesQwenKey(provider) && qwenKeyEdit.text.isBlank() -> qwenKeyEdit
        else -> null
    }

    /** 刷新首页上的摘要和三个入口右侧的状态。 */
    private fun refreshHome() {
        val service = when (provider) {
            Prefs.PROVIDER_LOCAL -> "本地"
            Prefs.PROVIDER_QWEN_LOCAL -> "通义千问 " + Prefs.QWEN_MODEL_LABELS[
                modelSpinner.selectedItemPosition.coerceIn(Prefs.QWEN_MODEL_LABELS.indices)
            ].substringBefore("（")
            Prefs.PROVIDER_GEMINI_QWEN -> "Gemini + 通义千问 " + Prefs.QWEN_MODEL_LABELS[
                modelSpinner.selectedItemPosition.coerceIn(Prefs.QWEN_MODEL_LABELS.indices)
            ].substringBefore("（")
            else -> "Gemini"
        }
        val sourceIndex = sourceSpinner.selectedItemPosition.coerceIn(Prefs.SOURCE_LANG_LABELS.indices)
        val source = Prefs.SOURCE_LANG_LABELS[sourceIndex]
        val target = Prefs.LANG_LABELS[langSpinner.selectedItemPosition.coerceIn(Prefs.LANG_LABELS.indices)]
        summary.text = "$service · $source → $target"

        // 当前翻译方式要用的 Key 填了没有
        val hasKey = missingKey() == null
        val needModel = provider == Prefs.PROVIDER_QWEN_LOCAL && !selectedLocalModel().isReady(this)
        navServiceValue.text = when {
            !hasKey && Prefs.usesGeminiKey(provider) && Prefs.usesQwenKey(provider) -> "两个 Key 都要填"
            !hasKey -> "还没填 Key"
            needModel && ModelDownloader.running -> "模型下载中"
            needModel -> "还没下载本地模型"
            else -> "Key 已填写"
        }
        navServiceValue.setTextColor(
            getColor(if (hasKey && !needModel) R.color.text_secondary else R.color.danger)
        )
        refreshFullLocal()

        navAppearanceValue.text = listOf(
            "字号" + Prefs.SIZE_LABELS[sizeSpinner.selectedItemPosition.coerceIn(Prefs.SIZE_LABELS.indices)],
            Prefs.TEXT_COLOR_LABELS[colorSpinner.selectedItemPosition.coerceIn(Prefs.TEXT_COLOR_LABELS.indices)],
        ).joinToString(" · ")

        val missing = missingPermissions()
        navHelpValue.text = if (missing.isEmpty()) "权限已就绪" else "未开启：" + missing.joinToString("、")
        navHelpValue.setTextColor(getColor(if (missing.isEmpty()) R.color.text_secondary else R.color.danger))
    }

    /** 刷新「本地原文识别模型」卡片：下载进度、按钮文字。 */
    private fun selectedLocalModel(): LocalAsrModel =
        LocalAsrModel.ALL[localModelSpinner.selectedItemPosition.coerceIn(LocalAsrModel.ALL.indices)]

    private fun refreshLocalModel() {
        val model = selectedLocalModel()
        val total = ModelDownloader.mb(model.totalBytes)
        val ready = model.isReady(this)
        val done = model.downloadedBytes(this)
        val busyOther = ModelDownloader.running && ModelDownloader.model !== model
        val downloading = ModelDownloader.running && !busyOther
        val error = if (ModelDownloader.model === model) ModelDownloader.error else null
        localModelStatus.setTextColor(getColor(R.color.text_primary))
        when {
            busyOther -> {
                localModelStatus.text = "另一个模型正在下载（${ModelDownloader.model?.name}），下完再下这个"
                localModelAction.text = ""
            }
            ModelDownloader.verifying -> {
                localModelStatus.text = "正在核对文件…"
                localModelAction.text = "暂停"
            }
            downloading -> {
                localModelStatus.text =
                    "下载中：${ModelDownloader.mb(done)} / $total MB（${done * 100 / model.totalBytes}%）" +
                        "\n请保持本页面打开，切到后台可能被系统暂停"
                localModelAction.text = "暂停"
            }
            ready -> {
                localModelStatus.text = "✓ 已下载（$total MB）"
                localModelAction.text = ""
            }
            error != null -> {
                localModelStatus.text = "下载失败：$error"
                localModelStatus.setTextColor(getColor(R.color.danger))
                localModelAction.text = if (done > 0) "继续下载" else "重新下载"
            }
            done > 0 -> {
                localModelStatus.text = "已暂停：${ModelDownloader.mb(done)} / $total MB"
                localModelAction.text = "继续下载"
            }
            else -> {
                localModelStatus.text = "未下载（约 $total MB）"
                localModelAction.text = "下载"
            }
        }
        // 下载期间不让屏幕熄灭：熄屏后系统可能暂停下载
        if (ModelDownloader.running) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        localModelAction.visibility = if (localModelAction.text.isEmpty()) View.GONE else View.VISIBLE
        localModelDelete.visibility =
            if (!downloading && !busyOther && (ready || done > 0)) View.VISIBLE else View.GONE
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

    private fun adapter(items: Array<String>) =
        ArrayAdapter(this, R.layout.item_spinner, items).apply {
            setDropDownViewResource(R.layout.item_spinner_dropdown)
        }

    // ================= 翻译服务与 Key =================

    private fun setupKeyField(edit: EditText, toggle: TextView) {
        var visible = false
        toggle.setOnClickListener {
            visible = !visible
            edit.inputType = InputType.TYPE_CLASS_TEXT or if (visible) {
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            edit.setSelection(edit.text.length)
            toggle.text = if (visible) "隐藏" else "显示"
        }
    }

    private fun savePrefs() {
        val prefs = Prefs(this)
        prefs.provider = provider
        prefs.cloudProvider = cloudProvider
        prefs.apiKey = geminiKeyEdit.text.toString().trim()
        prefs.qwenKey = qwenKeyEdit.text.toString().trim()
        prefs.qwenRegionIndex = regionSpinner.selectedItemPosition
        prefs.qwenModelIndex = modelSpinner.selectedItemPosition
        prefs.sourceLangIndex = sourceSpinner.selectedItemPosition
        prefs.langIndex = langSpinner.selectedItemPosition
        prefs.sizeIndex = sizeSpinner.selectedItemPosition
        prefs.backgroundIndex = opacitySpinner.selectedItemPosition
        prefs.textColorIndex = colorSpinner.selectedItemPosition
        prefs.showOriginal = originalSwitch.isChecked
        prefs.saveLogs = logSwitch.isChecked
        prefs.recordAudio = recordSwitch.isChecked
        prefs.localModelIndex = localModelSpinner.selectedItemPosition
    }

    // ================= 字幕外观 =================

    /**
     * 字幕外观改了：马上保存，正在翻译的话悬浮字幕立即换成新样子（不用停下重开）。
     * 和保存的一样（比如界面刚打开、控件恢复成保存的值）就什么都不做，免得字幕条无故闪一下。
     */
    private fun applyAppearance() {
        val prefs = Prefs(this)
        val size = sizeSpinner.selectedItemPosition
        val background = opacitySpinner.selectedItemPosition
        val color = colorSpinner.selectedItemPosition
        val original = originalSwitch.isChecked
        if (size == prefs.sizeIndex && background == prefs.backgroundIndex &&
            color == prefs.textColorIndex && original == prefs.showOriginal
        ) return
        prefs.sizeIndex = size
        prefs.backgroundIndex = background
        prefs.textColorIndex = color
        prefs.showOriginal = original
        CaptureService.appearanceChanged()
    }

    /** 按当前选的字号、背景、颜色刷新字幕预览。 */
    private fun refreshPreview() {
        val alpha = Prefs.BACKGROUNDS[opacitySpinner.selectedItemPosition.coerceIn(Prefs.BACKGROUNDS.indices)]
        val size = Prefs.SIZES[sizeSpinner.selectedItemPosition.coerceIn(Prefs.SIZES.indices)]
        val color = Prefs.TEXT_COLORS[colorSpinner.selectedItemPosition.coerceIn(Prefs.TEXT_COLORS.indices)]
        val transparent = alpha < 0x80
        preview.let { p ->
            p.bubble.background = SubtitleOverlay.barBackground(alpha, resources.displayMetrics.density)
            p.translation.setTextColor(color)
            p.translation.textSize = size
            p.translation.setShadowLayer(if (transparent) 6f else 4f, 0f, 1f, Color.BLACK)
            p.original.textSize = size * 0.68f
            p.original.setShadowLayer(if (transparent) 6f else 0f, 0f, 1f, Color.BLACK)
            p.original.visibility = if (originalSwitch.isChecked) View.VISIBLE else View.GONE
        }
    }

    // ================= 权限与帮助 =================

    private fun granted(permission: String) =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun notifyGranted() =
        Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS)

    /** 还没开启的权限的名字。通知不是必需的（只影响通知栏的“停止”按钮），不算在内。 */
    private fun missingPermissions(): List<String> = buildList {
        if (!canShowOverlay()) add("悬浮窗")
        if (!granted(Manifest.permission.RECORD_AUDIO)) add("录音")
    }

    private fun refreshPermissions() {
        showPermission(permOverlayValue, canShowOverlay())
        showPermission(permAudioValue, granted(Manifest.permission.RECORD_AUDIO))
        showPermission(permNotifyValue, notifyGranted())
    }

    private fun showPermission(view: TextView, ok: Boolean) {
        view.text = if (ok) "✓ 已开启" else "去开启"
        view.setTextColor(getColor(if (ok) R.color.success else R.color.accent))
    }

    /** 没授权就弹系统的授权框；已经授权，或系统不再弹框时，打开应用设置让用户自己改。 */
    private fun requestOrOpenSettings(permission: String) {
        if (granted(permission)) {
            openAppSettings()
        } else {
            requestPermissions(arrayOf(permission), REQ_PERMISSION_ONLY)
        }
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

    /** 把最近一次测试录音复制到“下载/Livesub”，然后弹出分享菜单。 */
    private fun exportLatestRecording() {
        if (CaptureService.running) {
            toast("请先停止翻译，录音结束后再导出")
            return
        }
        val file = WavRecorder.latest(this)
        if (file == null) {
            toast("还没有测试录音：打开“保存测试录音”后开始翻译一次")
            return
        }
        try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                put(MediaStore.MediaColumns.MIME_TYPE, "audio/wav")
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
                .setType("audio/wav")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(share, "发送测试录音"))
        } catch (e: Exception) {
            toast("导出失败：${e.message}")
        }
    }

    // ================= 开始翻译 =================

    private fun onStartClicked() {
        savePrefs()
        missingKey()?.let { edit ->
            // 直接带到填 Key 的地方
            toast(if (edit === qwenKeyEdit) "请先填写阿里云百炼的 API Key" else "请先填写 Gemini API Key")
            showPage(PAGE_SERVICE)
            edit.requestFocus()
            return
        }
        if (provider == Prefs.PROVIDER_LOCAL && !fullLocalReady()) {
            if (!ModelDownloader.running) ModelDownloader.start(this, LocalAsrModel.FULL_LOCAL)
            toast("本地模型还没下载完，已开始下载（约 1.3 GB，请连 Wi-Fi），下完再点开始")
            refreshFullLocal()
            return
        }
        if (provider == Prefs.PROVIDER_LOCAL && !LlamaNative.available) {
            toast("这台手机不支持本地翻译（需要 64 位 ARM 处理器），请改用云端 AI")
            return
        }
        if (provider == Prefs.PROVIDER_QWEN_LOCAL && !selectedLocalModel().isReady(this)) {
            toast(if (ModelDownloader.running) "本地识别模型还在下载，请稍等" else "请先下载本地识别模型")
            showPage(PAGE_SERVICE)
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
        if (!granted(Manifest.permission.RECORD_AUDIO)) needed += Manifest.permission.RECORD_AUDIO
        if (!notifyGranted()) needed += Manifest.permission.POST_NOTIFICATIONS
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
        refreshPermissions()
        refreshHome()
        when (requestCode) {
            REQ_PERMISSIONS ->
                if (granted(Manifest.permission.RECORD_AUDIO)) {
                    requestProjection()
                } else {
                    toast("需要“录音”权限才能捕获视频声音")
                }
            REQ_PERMISSION_ONLY ->
                // 系统没弹框就直接拒绝了（之前选过“不再询问”）：带去应用设置
                if (grantResults.any { it != PackageManager.PERMISSION_GRANTED } &&
                    permissions.none { shouldShowRequestPermissionRationale(it) }
                ) {
                    openAppSettings()
                }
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

    private fun openAppSettings() {
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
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
        /** 首页云端服务卡片从上到下对应的翻译方式。 */
        private val PROVIDER_OF_CARD = intArrayOf(
            Prefs.PROVIDER_GEMINI, Prefs.PROVIDER_GEMINI_QWEN, Prefs.PROVIDER_QWEN_LOCAL,
        )
        private const val PAGE_HOME = 0
        private const val PAGE_SERVICE = 1
        private const val PAGE_APPEARANCE = 2
        private const val PAGE_HELP = 3
        private const val STATE_PAGE = "page"
        private const val MAX_CONTENT_DP = 560
        private const val REQ_PERMISSIONS = 1
        private const val REQ_PROJECTION = 2
        private const val REQ_PERMISSION_ONLY = 3
    }
}
