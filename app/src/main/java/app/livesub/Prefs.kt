package app.livesub

import android.content.Context

/** 简单的本地设置存储。 */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("livesub", Context.MODE_PRIVATE)

    /**
     * 翻译方式：PROVIDER_GEMINI、PROVIDER_QWEN_LOCAL 或 PROVIDER_GEMINI_QWEN。
     * 旧版本还有“通义千问”（1）和“通义千问 + 实时原文”（2），已删除；存的是它们时改用 Gemini + 通义千问。
     */
    var provider: Int
        get() = when (val p = sp.getInt("provider", PROVIDER_GEMINI)) {
            PROVIDER_GEMINI, PROVIDER_QWEN_LOCAL, PROVIDER_GEMINI_QWEN -> p
            REMOVED_QWEN, REMOVED_QWEN_SPLIT -> PROVIDER_GEMINI_QWEN
            else -> PROVIDER_GEMINI
        }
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

    /** Livesub 服务器地址（地域选“Livesub 服务器”时用），例如 https://livesub.example.com。 */
    var relayUrl: String
        get() = sp.getString("relayUrl", DEFAULT_RELAY_URL) ?: DEFAULT_RELAY_URL
        set(value) = sp.edit().putString("relayUrl", value).apply()

    val usesRelay: Boolean
        get() = qwenRegionIndex == QWEN_REGION_RELAY

    /** 通义千问连哪里（https://…，结尾不带 /）：百炼北京、新加坡，或 Livesub 服务器。 */
    val qwenBaseUrl: String
        get() = if (usesRelay) normalizeRelayUrl(relayUrl) else QWEN_HOSTS[qwenRegionIndex]

    var qwenModelIndex: Int
        get() = sp.getInt("qwenModel", 0).coerceIn(QWEN_MODELS.indices)
        set(value) = sp.edit().putInt("qwenModel", value).apply()

    /** 视频语言：0 = 自动识别。本地原文和 Qwen3.5 按它识别；Gemini 只当作提示；Qwen3.8 不支持。 */
    var sourceLangIndex: Int
        get() = sp.getInt("sourceLang", 0).coerceIn(SOURCE_LANG_CODES.indices)
        set(value) = sp.edit().putInt("sourceLang", value).apply()

    /** 本地原文用哪个模型（LocalAsrModel.ALL 里的下标）。 */
    var localModelIndex: Int
        get() = sp.getInt("localModel", 0).coerceIn(LocalAsrModel.ALL.indices)
        set(value) = sp.edit().putInt("localModel", value).apply()

    val localModel: LocalAsrModel
        get() = LocalAsrModel.ALL[localModelIndex]

    /** 保存测试录音：把开始翻译后的前几分钟声音存成 WAV，方便拿去测试识别模型。 */
    var recordAudio: Boolean
        get() = sp.getBoolean("recordAudio", false)
        set(value) = sp.edit().putBoolean("recordAudio", value).apply()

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

    /**
     * 字幕条的位置和大小（像素）按屏幕分别保存：竖屏、横屏、折叠屏的外屏和内屏各记各的，
     * 切换屏幕时用对应的那一份。screen 是“宽x高”，例如 1080x2400。
     * 返回 [x, y, 宽, 高]，-1 表示没存过（用默认值）；高度默认随文字自动变化。
     * 旧版本不分屏幕、只存一份：升级后第一次用到时，把它算作当前这块屏幕的，之后不再沿用，
     * 免得在别的屏幕（比如折叠屏展开后）套用不合适的位置。
     */
    fun overlayGeometry(screen: String): IntArray {
        if (LEGACY_OVERLAY_KEYS.any { sp.contains(it) }) {
            val editor = sp.edit()
            for ((legacy, suffix) in LEGACY_OVERLAY_KEYS.zip(listOf("x", "y", "w", "h"))) {
                val value = sp.getInt(legacy, -1)
                if (value >= 0 && !sp.contains("ov_${screen}_$suffix")) editor.putInt("ov_${screen}_$suffix", value)
                editor.remove(legacy)
            }
            editor.commit()
        }
        return intArrayOf(
            sp.getInt("ov_${screen}_x", -1),
            sp.getInt("ov_${screen}_y", -1),
            sp.getInt("ov_${screen}_w", -1),
            sp.getInt("ov_${screen}_h", -1),
        )
    }

    fun saveOverlayPosition(screen: String, x: Int, y: Int) {
        sp.edit().putInt("ov_${screen}_x", x).putInt("ov_${screen}_y", y).apply()
    }

    fun saveOverlaySize(screen: String, w: Int, h: Int) {
        sp.edit().putInt("ov_${screen}_w", w).putInt("ov_${screen}_h", h).apply()
    }

    /** 所有屏幕的字幕条都还原成默认大小和位置。 */
    fun resetOverlayGeometry() {
        val editor = sp.edit()
        for (key in sp.all.keys) {
            if (key.startsWith("ov_") || key in LEGACY_OVERLAY_KEYS) editor.remove(key)
        }
        editor.apply()
    }

    /** 当前服务商要用的 Key（Gemini + 通义千问 要两个）。 */
    val activeKeys: List<String>
        get() = buildList {
            if (usesGeminiKey(provider)) add(apiKey)
            if (usesQwenKey(provider)) add(qwenKey)
        }

    /** 源语言代码，空字符串 = 自动识别。 */
    val sourceLangCode: String
        get() = SOURCE_LANG_CODES[sourceLangIndex]


    val qwenModel: String
        get() = QWEN_MODELS[qwenModelIndex]

    val qwenRegionLabel: String
        get() = QWEN_REGION_LABELS[qwenRegionIndex]

    /** Gemini 用的目标语言代码。 */
    val langCode: String
        get() = LANG_CODES[langIndex.coerceIn(LANG_CODES.indices)]

    /** 文字翻译模型（临时译文）用的目标语言名。 */
    val mtLangName: String
        get() = MT_LANG_NAMES[langIndex.coerceIn(MT_LANG_NAMES.indices)]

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
        // 数值存在设置里，不能改
        const val PROVIDER_GEMINI = 0
        private const val REMOVED_QWEN = 1
        private const val REMOVED_QWEN_SPLIT = 2
        /** 通义千问同传出正式译文 + 手机本地模型出蓝字。 */
        const val PROVIDER_QWEN_LOCAL = 3
        /** 混合模式：Gemini 出蓝字（正在说 + 临时译文），通义千问出正式原文和译文。两个 Key 都要。 */
        const val PROVIDER_GEMINI_QWEN = 4

        fun usesQwenKey(provider: Int) = provider == PROVIDER_QWEN_LOCAL || provider == PROVIDER_GEMINI_QWEN

        fun usesGeminiKey(provider: Int) = provider == PROVIDER_GEMINI || provider == PROVIDER_GEMINI_QWEN

        val SOURCE_LANG_LABELS = arrayOf("自动识别", "韩语", "日语", "英语", "中文")
        val SOURCE_LANG_CODES = arrayOf("", "ko", "ja", "en", "zh")

        val QWEN_REGION_LABELS = arrayOf("中国大陆（北京）", "国际（新加坡）", "Livesub 服务器")
        private val QWEN_HOSTS = arrayOf("https://dashscope.aliyuncs.com", "https://dashscope-intl.aliyuncs.com")
        /** 地域选它时，不直连百炼，改连 Livesub 服务器（server/ 目录），Key 填账号令牌。 */
        const val QWEN_REGION_RELAY = 2
        /** 正式上线后填服务器地址，用户就不用自己填了。 */
        const val DEFAULT_RELAY_URL = ""

        /** 补上 https://、去掉结尾的 /。没写协议时默认 https。 */
        fun normalizeRelayUrl(raw: String): String {
            val url = raw.trim().trimEnd('/')
            if (url.isEmpty()) return url
            return if (url.startsWith("https://") || url.startsWith("http://")) url else "https://$url"
        }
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

        private val LEGACY_OVERLAY_KEYS = listOf("overlayX", "overlayY", "overlayW", "overlayH")

        val SIZE_LABELS = arrayOf("小", "中", "大", "特大")
        val SIZES = floatArrayOf(15f, 18f, 22f, 26f)
    }
}
