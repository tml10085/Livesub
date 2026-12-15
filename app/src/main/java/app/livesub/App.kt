package app.livesub

import android.app.Application

/**
 * 只为了让不持有 Context 的类（各种翻译客户端、下载器）也能取界面文字：
 * 文字放在 res/values（英文）和 res/values-zh（中文），系统按手机语言选。日志仍然只写中文。
 */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    companion object {
        @Volatile var instance: App? = null
            private set
    }
}

/** 取一条界面文字（按手机语言）。单元测试里没有 App，返回资源编号和参数，方便断言。 */
fun tr(id: Int, vararg args: Any?): String =
    App.instance?.getString(id, *args) ?: "#$id ${args.joinToString()}"
