package app.livesub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LocalTranslatorTest {
    /**
     * 假的翻译引擎：中止标志的行为和 llama_jni.cpp 一样（设上后一直保留，直到 clearAbort）。
     * 临时译文（流式提示）要算到被中止或 liveMs 毫秒为止，正式译文立刻返回。
     */
    private class FakeEngine(val liveMs: Long = 5_000, val formalMs: Long = 0) : LocalTranslator.Engine {
        @Volatile var aborted = false
        val calls: MutableList<String> = Collections.synchronizedList(ArrayList())
        val liveStarted = CountDownLatch(1)
        var throwOnGenerate: Throwable? = null

        override fun load() = ""
        override fun abort() { aborted = true }
        override fun clearAbort() { aborted = false }
        override fun free() {}

        override fun generate(prompt: String, maxTokens: Int): LlamaNative.Result {
            throwOnGenerate?.let { throw it }
            val live = prompt.contains("【待翻译文本】")
            val text = prompt.substringAfterLast("\n").substringBefore("<")
            calls.add((if (live) "live:" else "formal:") + text)
            if (aborted) throw IllegalStateException(LocalTranslator.ABORTED)
            if (live) liveStarted.countDown()
            val until = System.currentTimeMillis() + if (live) liveMs else formalMs
            while (System.currentTimeMillis() < until) {
                if (aborted) return LlamaNative.Result("", 10, 10, 100, 1, 100, true)
                Thread.sleep(5)
            }
            return LlamaNative.Result("译:$text", 10, 10, 100, 1, 100, false)
        }
    }

    private class Recorder : LocalTranslator.Callback {
        val formal: MutableList<Pair<String, String>> = Collections.synchronizedList(ArrayList())
        val live: MutableList<String> = Collections.synchronizedList(ArrayList())
        @Volatile var fatal: String? = null
        val ready = CountDownLatch(1)
        val formalDone = CountDownLatch(1)
        val fatalDone = CountDownLatch(1)
        override fun onReady() = ready.countDown()
        override fun onFormal(original: String, translation: String) {
            formal.add(original to translation)
            formalDone.countDown()
        }
        override fun onLive(segment: Int, translation: String) { live.add(translation) }
        override fun onFatal(message: String) {
            fatal = message
            fatalDone.countDown()
        }
    }

    private fun translator(engine: FakeEngine, cb: Recorder) =
        LocalTranslator(engine, LocalTranslator.Target("中文", "Chinese", true), cb, log = {}, clock = { System.currentTimeMillis() })

    @Test
    fun formalCancelsRunningLiveWithoutCountingAsSlow() {
        val engine = FakeEngine(liveMs = 10_000)
        val cb = Recorder()
        val t = translator(engine, cb)
        t.start()
        assertTrue(cb.ready.await(2, TimeUnit.SECONDS))
        repeat(10) { seg ->
            t.live(seg, "말하는 중 $seg")
            assertTrue(waitFor { engine.calls.any { it == "live:말하는 중 $seg" } })
            val started = System.currentTimeMillis()
            t.endLive(seg)
            t.formal("말 $seg")
            assertTrue(waitFor { cb.formal.size == seg + 1 })
            // 正式译文不用等那次临时译文算完（10 秒）
            assertTrue(System.currentTimeMillis() - started < 2_000)
        }
        // 被主动中止的临时译文不算“手机太慢”
        assertFalse(t.liveDisabled)
        t.stop()
    }

    @Test
    fun formalBacklogDropsOldest() {
        val engine = FakeEngine(formalMs = 300)
        val cb = Recorder()
        val t = translator(engine, cb)
        t.start()
        assertTrue(cb.ready.await(2, TimeUnit.SECONDS))
        for (i in 1..8) t.formal("문장 $i")
        assertTrue(waitFor(5_000) { cb.formal.isNotEmpty() && cb.formal.last().first == "문장 8" })
        // 第一句已经在算；后面积压最多 3 句，其余丢掉
        assertTrue(cb.formal.size <= 4)
        assertEquals("문장 8", cb.formal.last().first)
        t.stop()
    }

    @Test
    fun noTranslationAfterStop() {
        val engine = FakeEngine(liveMs = 10_000)
        val cb = Recorder()
        val t = translator(engine, cb)
        t.start()
        assertTrue(cb.ready.await(2, TimeUnit.SECONDS))
        t.live(1, "말하는 중")
        assertTrue(engine.liveStarted.await(2, TimeUnit.SECONDS))
        t.stop()
        // 停止后正在算的那次被中止，之后不再开始新的翻译
        Thread.sleep(200)
        val n = engine.calls.size
        t.formal("늦게 온 문장")
        Thread.sleep(200)
        assertEquals(n, engine.calls.size)
        assertTrue(cb.live.isEmpty())
    }

    @Test
    fun threadDeathIsReported() {
        val engine = FakeEngine()
        engine.throwOnGenerate = OutOfMemoryError("测试")
        val cb = Recorder()
        val t = translator(engine, cb)
        t.start()
        assertTrue(cb.ready.await(2, TimeUnit.SECONDS))
        t.formal("문장")
        assertTrue(cb.fatalDone.await(2, TimeUnit.SECONDS))
        assertTrue(cb.fatal!!.contains("测试"))
        t.stop()
    }

    private fun waitFor(ms: Long = 3_000, cond: () -> Boolean): Boolean {
        val until = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < until) {
            if (cond()) return true
            Thread.sleep(10)
        }
        return cond()
    }
}
