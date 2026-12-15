package app.livesub

/**
 * llama.cpp 的 JNI 接口（app/src/main/cpp/llama_jni.cpp）。
 * 除了 abort，都只能在同一个线程上调用（LocalTranslator 的翻译线程）。
 */
object LlamaNative {
    /** 没有对应的 native 库（比如不是 64 位 ARM 手机）时为 false。 */
    val available: Boolean by lazy {
        try {
            System.loadLibrary("livesub-llama")
            true
        } catch (e: Throwable) {
            LogStore.log("翻译", "本地翻译库加载失败：${e.message}")
            false
        }
    }

    external fun load(libDir: String, path: String, threads: Int, nCtx: Int): String
    external fun backend(): String
    external fun abort()
    external fun clearAbort()
    external fun generate(prompt: String, maxTokens: Int): String
    external fun free()

    /** 一次翻译的结果。 */
    class Result(
        val text: String,
        val promptTokens: Int,
        /** 实际重新计算的提示记号（其余的从上一次的缓存里复用）。 */
        val computed: Int,
        val promptMs: Long,
        val genTokens: Int,
        val genMs: Long,
        val aborted: Boolean,
    ) {
        val totalMs get() = promptMs + genMs
    }

    /** 解析 generate 的返回值；出错时抛 IllegalStateException。 */
    fun parse(raw: String): Result {
        if (raw.startsWith("!")) throw IllegalStateException(raw.substring(1))
        val p = raw.split('\u0001')
        if (p.size < 7) throw IllegalStateException("返回格式不对")
        return Result(p[0], p[1].toInt(), p[2].toInt(), p[3].toLong(), p[4].toInt(), p[5].toLong(), p[6] == "1")
    }
}
