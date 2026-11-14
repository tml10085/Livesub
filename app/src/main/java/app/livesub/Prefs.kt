package app.livesub

import android.content.Context

/** 简单的本地设置存储。 */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("livesub", Context.MODE_PRIVATE)

    /** 翻译服务：PROVIDER_GEMINI 或 PROVIDER_QWEN。 */
    var provider: Int
        get() = sp.getInt("provider", PROVIDER_GEMINI).coerceIn(PROVIDER_LABELS.indices)
        set(value) = sp.edit().putInt("provider", value).apply()

    /** Gemini 的 Key（沿用旧版本的存储名）。 */
    var apiKey: String
        get() = sp.getString("apiKey", "") ?: ""
        set(value) = sp.edit().putString("apiKey", value).apply()

    var qwenKey: String
        get() = sp.getString("qwenKey", "") ?: ""
        set(value) = sp.edit().putString("qwenKey", value).apply()

    var qwenRegionIndex: Int
        get() = sp.getInt("qwenRegion", 0).coerceIn(QWEN_REGION_LABELS.indices)
        set(value) = sp.edit().putInt("qwenRegion", value).apply()

    var qwenModelIndex: Int
        get() = sp.getInt("qwenModel", 0).coerceIn(QWEN_MODELS.indices)
        set(value) = sp.edit().putInt("qwenModel", value).apply()

    /** 视频语言：0 = 自动识别。快速字幕和 Qwen3.5 按它识别；Gemini 只当作提示；Qwen3.8 不支持。 */
    var sourceLangIndex: Int
        get() = sp.getInt("sourceLang", 0).coerceIn(SOURCE_LANG_CODES.indices)
        set(value) = sp.edit().putInt("sourceLang", value).apply()

    var langIndex: Int
        get() = sp.getInt("langIndex", 0)
        set(value) = sp.edit().putInt("langIndex", value).apply()

    var sizeIndex: Int
        get() = sp.getInt("sizeIndex", 1)
        set(value) = sp.edit().putInt("sizeIndex", value).apply()

    var saveLogs: Boolean
        get() = sp.getBoolean("saveLogs", true)
        set(value) = sp.edit().putBoolean("saveLogs", value).apply()

    /**
     * 背景选项（透明 / 浅 / 中 / 深）。旧版本存的 opacityIndex 没有“透明”，
     * 下标要加 1 才对得上。
     */
    var backgroundIndex: Int
        get() {
            val index = if (sp.contains("backgroundIndex")) {
                sp.getInt("backgroundIndex", 2)
            } else {
                sp.getInt("opacityIndex", 1) + 1
            }
            return index.coerceIn(BACKGROUNDS.indices)
        }
        set(value) = sp.edit().putInt("backgroundIndex", value).apply()

    var textColorIndex: Int
        get() = sp.getInt("textColorIndex", 0).coerceIn(TEXT_COLORS.indices)
        set(value) = sp.edit().putInt("textColorIndex", value).apply()

    var showOriginal: Boolean
        get() = sp.getBoolean("showOriginal", true)
        set(value) = sp.edit().putBoolean("showOriginal", value).apply()

    /** 字幕条的位置和大小（像素），-1 表示用默认值；高度默认随文字自动变化。 */
    var overlayX: Int
        get() = sp.getInt("overlayX", -1)
        set(value) = sp.edit().putInt("overlayX", value).apply()

    var overlayY: Int
        get() = sp.getInt("overlayY", -1)
        set(value) = sp.edit().putInt("overlayY", value).apply()

    var overlayW: Int
        get() = sp.getInt("overlayW", -1)
        set(value) = sp.edit().putInt("overlayW", value).apply()

    var overlayH: Int
        get() = sp.getInt("overlayH", -1)
        set(value) = sp.edit().putInt("overlayH", value).apply()

    fun resetOverlayGeometry() {
        sp.edit()
            .putInt("overlayX", -1)
            .putInt("overlayY", -1)
            .putInt("overlayW", -1)
            .putInt("overlayH", -1)
            .apply()
    }

    /** 当前服务商用的 Key。 */
    val activeKey: String
        get() = if (usesQwenKey(provider)) qwenKey else apiKey

    /** 源语言代码，空字符串 = 自动识别。 */
    val sourceLangCode: String
        get() = SOURCE_LANG_CODES[sourceLangIndex]

    /** 文字翻译模型（qwen-mt）用的目标语言英文名。 */
    val mtLangName: String
        get() = MT_LANG_NAMES[langIndex.coerceIn(MT_LANG_NAMES.indices)]

    val providerLabel: String
        get() = PROVIDER_LABELS[provider]

    val qwenModel: String
        get() = QWEN_MODELS[qwenModelIndex]

    val qwenRegionLabel: String
        get() = QWEN_REGION_LABELS[qwenRegionIndex]

    /** Gemini 用的目标语言代码。 */
    val langCode: String
        get() = LANG_CODES[langIndex.coerceIn(LANG_CODES.indices)]

    /** Qwen 用的目标语言代码（Qwen 没有单独的繁体中文代码）。 */
    val qwenLangCode: String
        get() = QWEN_LANG_CODES[langIndex.coerceIn(QWEN_LANG_CODES.indices)]

    val langLabel: String
        get() = LANG_LABELS[langIndex.coerceIn(LANG_LABELS.indices)]

    val textSizeSp: Float
        get() = SIZES[sizeIndex.coerceIn(SIZES.indices)]

    /** 字幕条背景的不透明度（0–255，0 为完全透明）。 */
    val backgroundAlpha: Int
        get() = BACKGROUNDS[backgroundIndex]

    /** 译文颜色（ARGB）。 */
    val textColor: Int
        get() = TEXT_COLORS[textColorIndex]

    companion object {
        const val PROVIDER_GEMINI = 0
        const val PROVIDER_QWEN = 1
        /** 阿里的语音识别 + 文字翻译，原文逐字出、译文按句出。和通义千问共用 Key 和地域。 */
        const val PROVIDER_QWEN_SPLIT = 2
        val PROVIDER_LABELS = arrayOf("Google Gemini", "阿里 通义千问 Qwen", "阿里 快速字幕")

        fun usesQwenKey(provider: Int) = provider == PROVIDER_QWEN || provider == PROVIDER_QWEN_SPLIT

        val SOURCE_LANG_LABELS = arrayOf("自动识别", "韩语", "日语", "英语", "中文")
        val SOURCE_LANG_CODES = arrayOf("", "ko", "ja", "en", "zh")

        val QWEN_REGION_LABELS = arrayOf("中国大陆（北京）", "国际（新加坡）")
        val QWEN_MODEL_LABELS = arrayOf("Qwen3.8（最新）", "Qwen3.5")
        val QWEN_MODELS = arrayOf(
            "qwen3.8-livetranslate-flash-realtime",
            "qwen3.5-livetranslate-flash-realtime",
        )

        val BACKGROUND_LABELS = arrayOf("透明", "浅", "中", "深")
        val BACKGROUNDS = intArrayOf(0x00, 0x66, 0xB3, 0xE6)

        val TEXT_COLOR_LABELS = arrayOf("白色", "黄色", "青色", "绿色", "粉色")
        val TEXT_COLORS = intArrayOf(
            0xFFFFFFFF.toInt(),
            0xFFFFE14D.toInt(),
            0xFF7FE7FF.toInt(),
            0xFF9CF59C.toInt(),
            0xFFFFADD2.toInt(),
        )

        val LANG_LABELS = arrayOf("简体中文", "繁體中文", "English", "Dansk")
        val LANG_CODES = arrayOf("zh-Hans", "zh-Hant", "en", "da")
        val QWEN_LANG_CODES = arrayOf("zh", "zh", "en", "da")
        val MT_LANG_NAMES = arrayOf("Chinese", "Traditional Chinese", "English", "Danish")

        val SIZE_LABELS = arrayOf("小", "中", "大", "特大")
        val SIZES = floatArrayOf(15f, 18f, 22f, 26f)
    }
}
