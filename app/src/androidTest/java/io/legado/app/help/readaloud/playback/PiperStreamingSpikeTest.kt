package io.legado.app.help.readaloud.playback

import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 临时 Spike A：量化 sherpa-onnx generateWithCallback 的回调粒度与中止行为。
 *
 * 注意：
 * - JNI 以 "([F)Ljava/lang/Integer;" 查找回调，Kotlin lambda 签名不匹配，
 *   故统一使用 [StreamingCallback]（Java，返回装箱 Integer）。
 * - 回调返回 **1 = 继续，0 = 停止**（与官方示例一致）。
 *
 * 验证后删除，不合并。
 */
@RunWith(AndroidJUnit4::class)
class PiperStreamingSpikeTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val modelKey get() = PiperModelManager.MODELS.first().key
    private val tag = "PiperSpike"

    private fun newEngine() = PiperEngine(context, modelKey)

    @Test
    fun crossSentenceCallbackGranularity() {
        val engine = newEngine()
        try {
            val text = "你好，世界。今天天气不错。"
            var cbIndex = 0
            var firstAtMs = -1L
            var sumSamples = 0
            val chunkSizes = mutableListOf<Int>()
            val start = SystemClock.elapsedRealtime()
            val callback = StreamingCallback { chunk ->
                cbIndex += 1
                if (firstAtMs < 0) firstAtMs = SystemClock.elapsedRealtime() - start
                sumSamples += chunk.size
                chunkSizes += chunk.size
                Log.i(tag, "cross cb#$cbIndex size=${chunk.size} at=${SystemClock.elapsedRealtime() - start}ms")
                1
            }
            val streamed = engine.synthesizeWithCallback(text, 1f, callback)
            Log.i(
                tag,
                "cross model=$modelKey callbacks=${callback.calls} first=${firstAtMs}ms " +
                    "sum=$sumSamples returned=${streamed.size} chunks=$chunkSizes",
            )
            assertTrue("callback count should be >= 2, was ${callback.calls}", callback.calls >= 2)
            assertEquals(streamed.size, sumSamples)
        } finally {
            engine.close()
        }
    }

    @Test
    fun singleSentenceCallbackGranularity() {
        val engine = newEngine()
        try {
            val text = "今天天气真不错。"
            var firstAtMs = -1L
            var sumSamples = 0
            val chunkSizes = mutableListOf<Int>()
            val start = SystemClock.elapsedRealtime()
            val callback = StreamingCallback { chunk ->
                if (firstAtMs < 0) firstAtMs = SystemClock.elapsedRealtime() - start
                sumSamples += chunk.size
                chunkSizes += chunk.size
                1
            }
            val streamed = engine.synthesizeWithCallback(text, 1f, callback)
            Log.i(
                tag,
                "single model=$modelKey callbacks=${callback.calls} first=${firstAtMs}ms " +
                    "sum=$sumSamples returned=${streamed.size} chunks=$chunkSizes",
            )
            assertEquals(streamed.size, sumSamples)
        } finally {
            engine.close()
        }
    }

    @Test
    fun abortStopsGeneration() {
        val engine = newEngine()
        try {
            val text = "你好，世界。今天天气不错。"
            var firstChunk = -1
            val callback = StreamingCallback { chunk ->
                if (firstChunk < 0) firstChunk = chunk.size
                0
            }
            val partial = engine.synthesizeWithCallback(text, 1f, callback)
            Log.i(
                tag,
                "abort model=$modelKey callbacks=${callback.calls} firstChunk=$firstChunk partial=${partial.size}",
            )
            assertTrue("should call back at least once", callback.calls >= 1)
            assertTrue(
                "stopped partial (${partial.size}) should not exceed first chunk ($firstChunk)",
                partial.size <= firstChunk,
            )
        } finally {
            engine.close()
        }
    }
}
