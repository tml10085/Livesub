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

    var showOriginal: Boolean
        get() = sp.getBoolean("showOriginal", true)
        set(value) = sp.edit().putBoolean("showOriginal", value).apply()

    /** 字幕条上次被拖到的纵向位置（像素），-1 表示用默认位置。 */
    var overlayY: Int
        get() = sp.getInt("overlayY", -1)
        set(value) = sp.edit().putInt("overlayY", value).apply()

    val langCode: String
        get() = LANG_CODES[langIndex.coerceIn(LANG_CODES.indices)]

    val textSizeSp: Float
        get() = SIZES[sizeIndex.coerceIn(SIZES.indices)]

    companion object {
        val LANG_LABELS = arrayOf("简体中文", "繁體中文", "English", "Dansk")
        val LANG_CODES = arrayOf("zh-Hans", "zh-Hant", "en", "da")
        val SIZE_LABELS = arrayOf("小", "中", "大", "特大")
        val SIZES = floatArrayOf(15f, 18f, 22f, 26f)
    }
}
