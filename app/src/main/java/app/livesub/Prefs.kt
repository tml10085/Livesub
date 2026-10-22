package app.livesub

import android.content.Context

/** 简单的本地设置存储。 */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("livesub", Context.MODE_PRIVATE)

    var apiKey: String
        get() = sp.getString("apiKey", "") ?: ""
        set(value) = sp.edit().putString("apiKey", value).apply()

    var langIndex: Int
        get() = sp.getInt("langIndex", 0)
        set(value) = sp.edit().putInt("langIndex", value).apply()

    var sizeIndex: Int
        get() = sp.getInt("sizeIndex", 1)
        set(value) = sp.edit().putInt("sizeIndex", value).apply()

    var saveLogs: Boolean
        get() = sp.getBoolean("saveLogs", true)
        set(value) = sp.edit().putBoolean("saveLogs", value).apply()

    var opacityIndex: Int
        get() = sp.getInt("opacityIndex", 1)
        set(value) = sp.edit().putInt("opacityIndex", value).apply()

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

    val langCode: String
        get() = LANG_CODES[langIndex.coerceIn(LANG_CODES.indices)]

    val langLabel: String
        get() = LANG_LABELS[langIndex.coerceIn(LANG_LABELS.indices)]

    val textSizeSp: Float
        get() = SIZES[sizeIndex.coerceIn(SIZES.indices)]

    /** 字幕条背景的不透明度（0–255）。 */
    val backgroundAlpha: Int
        get() = OPACITIES[opacityIndex.coerceIn(OPACITIES.indices)]

    companion object {
        val OPACITY_LABELS = arrayOf("浅", "中", "深")
        val OPACITIES = intArrayOf(0x66, 0xB3, 0xE6)

        val LANG_LABELS = arrayOf("简体中文", "繁體中文", "English", "Dansk")
        val LANG_CODES = arrayOf("zh-Hans", "zh-Hant", "en", "da")

        val SIZE_LABELS = arrayOf("小", "中", "大", "特大")
        val SIZES = floatArrayOf(15f, 18f, 22f, 26f)
    }
}
