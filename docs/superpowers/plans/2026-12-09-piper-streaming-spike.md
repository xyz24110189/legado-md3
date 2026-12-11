# Piper 流式 Spike 实施计划（Phase 3）

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 用两个一次性 spike 回答“Piper 能否通过流式显著降低首声延迟”，产出数据并据此选定方案 A / C（或 B）。

**Architecture:** Spike A 在真机 `androidTest` 中调用 `OfflineTts.generateWithCallback`，量化回调粒度与中止行为；通过后 Spike B 用一个 `PipedOutputStream` 生产“未知长度 WAV + 增量 PCM16”，经自定义 `DataSource` 喂给 Media3 ExoPlayer，验证能否连续播放到 `STATE_ENDED`。spike 代码标注临时，不合并。

**Tech Stack:** Kotlin 2.4 / AGP 9.2.1 / sherpa-onnx 1.13.8 AAR / Media3 ExoPlayer / androidx.test / JUnit4。

**前置条件**
- 工作区在 `main`，已含 Phase 1/2 改动；本计划**不提交**（除非用户明确要求）。
- 本地必须存在未入库的 TTS 资产：`app/src/main/assets/piper/{xiao_ya,chaowen,baker}`（缺失则任何构建失败）。
- 已存在 `app/google-services.json`。
- 连接一台真机（native 库仅 Android 可用）。
- `JAVA_HOME` 指向 JDK 21：`$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'`。

**Spec:** `docs/superpowers/specs/2026-12-09-piper-streaming-spike-design.md`

**进度（2026-12-09）：** Task 1 ✅、Task 2 ✅（模拟器实测，见 spec §12）、Task 3 ✅、Task 4 ✅、Task 5 ✅。结论：方案 A 不可行 → **方案 C**（见 spec §13）。Task 6 待办。

---

## 文件结构

- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperEngine.kt`
  - 新增 `internal fun synthesizeWithCallback(text, speed, onChunk): FloatArray`（临时桥接，最终实现大概率保留）。
- Create: `app/src/androidTest/java/io/legado/app/help/readaloud/playback/PiperStreamingSpikeTest.kt`
  - Spike A：回调次数、首块时刻、总量一致性、中止。
- Create: `app/src/androidTest/java/io/legado/app/help/readaloud/playback/StreamingCallback.java`
  - JNI 要求 `invoke([F)Ljava/lang/Integer;`，Kotlin lambda 不匹配，用 Java 实现回调。
- Create: `app/src/androidTest/java/io/legado/app/help/readaloud/playback/ExoPlayerGrowingWavSpikeTest.kt`
  - Spike B：`PipedDataSource` + `ProgressiveMediaSource` + `WavExtractor` 播放未知长度 WAV。

---

### Task 1: 给 PiperEngine 加流式桥接

**Files:**
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperEngine.kt`

- [ ] **Step 1: 在 `synthesize` 方法后插入桥接方法**

在 `PiperEngine.kt` 的 `fun synthesize(...)` 结束的 `}` 之后、`fun sampleRate()` 之前插入：

```kotlin
    /**
     * 临时 Spike 桥接：流式合成，逐块回调 PCM（float32）。
     * 回调返回 1 继续，0 中止并返回已生成部分（JNI 语义，已实测）。
     */
    internal fun synthesizeWithCallback(
        text: String,
        speed: Float,
        onChunk: (FloatArray) -> Int,
    ): FloatArray = runCatching {
        tts.generateWithCallback(
            text, 0, speed.coerceIn(0.5f, 2.0f), onChunk,
        ).samples
    }.getOrElse {
        AppLog.put("PiperEngine synthesizeWithCallback failed: ${it.localizedMessage}", it)
        FloatArray(0)
    }
```

- [ ] **Step 2: 编译验证**

Run: `$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'; .\gradlew.bat :app:compileAppDebugKotlin`
Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 3: 按需提交（用户要求时）**

```bash
git add app/src/main/java/io/legado/app/help/readaloud/playback/PiperEngine.kt
git commit -m "feat(piper): add streaming synthesis bridge for spike"
```

---

### Task 2: Spike A — 回调粒度测试

**Files:**
- Create: `app/src/androidTest/java/io/legado/app/help/readaloud/playback/PiperStreamingSpikeTest.kt`
- Create: `app/src/androidTest/java/io/legado/app/help/readaloud/playback/StreamingCallback.java`

> **执行偏差（2026-12-09 已实测）：** 下方示例用 Kotlin lambda 会触发 JNI `NoSuchMethodError`（JNI 要求 `invoke([F)Ljava/lang/Integer;`），实际改用 `StreamingCallback.java`；回调语义为 **1=继续、0=停止**（示例中的 0/1 已过时）。以工作区实际文件为准。

- [x] **Step 1: 写 Spike A 测试**

创建 `PiperStreamingSpikeTest.kt`：

```kotlin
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
            var callbacks = 0
            var firstAtMs = -1L
            var streamedSamples = 0
            val start = SystemClock.elapsedRealtime()
            val streamed = engine.synthesizeWithCallback(text, 1f) { chunk ->
                callbacks += 1
                if (firstAtMs < 0) firstAtMs = SystemClock.elapsedRealtime() - start
                streamedSamples += chunk.size
                Log.i(tag, "cross cb#$callbacks size=${chunk.size} at=${SystemClock.elapsedRealtime() - start}ms")
                0
            }
            val full = engine.synthesize(text, 1f)
            Log.i(
                tag,
                "cross model=$modelKey callbacks=$callbacks first=${firstAtMs}ms " +
                    "streamed=$streamedSamples full=${full.size} returned=${streamed.size}",
            )
            assertTrue("callback count should be >= 2, was $callbacks", callbacks >= 2)
            assertEquals(full.size, streamed.size)
        } finally {
            engine.close()
        }
    }

    @Test
    fun singleSentenceCallbackGranularity() {
        val engine = newEngine()
        try {
            val text = "今天天气真不错。"
            var callbacks = 0
            var firstAtMs = -1L
            var streamedSamples = 0
            val start = SystemClock.elapsedRealtime()
            val streamed = engine.synthesizeWithCallback(text, 1f) { chunk ->
                callbacks += 1
                if (firstAtMs < 0) firstAtMs = SystemClock.elapsedRealtime() - start
                streamedSamples += chunk.size
                0
            }
            val full = engine.synthesize(text, 1f)
            Log.i(
                tag,
                "single model=$modelKey callbacks=$callbacks first=${firstAtMs}ms " +
                    "streamed=$streamedSamples full=${full.size} returned=${streamed.size}",
            )
            assertEquals(full.size, streamed.size)
        } finally {
            engine.close()
        }
    }

    @Test
    fun abortStopsGeneration() {
        val engine = newEngine()
        try {
            val text = "你好，世界。今天天气不错。"
            var callbacks = 0
            val partial = engine.synthesizeWithCallback(text, 1f) {
                callbacks += 1
                1
            }
            val full = engine.synthesize(text, 1f)
            Log.i(
                tag,
                "abort model=$modelKey callbacks=$callbacks partial=${partial.size} full=${full.size}",
            )
            assertTrue("should call back at least once", callbacks >= 1)
            assertTrue("aborted size must be <= full size", partial.size <= full.size)
        } finally {
            engine.close()
        }
    }
}
```

- [ ] **Step 2: 编译测试代码**

Run: `$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'; .\gradlew.bat :app:compileAppDebugAndroidTestKotlin`
Expected: `BUILD SUCCESSFUL`。

若报 `Cannot access 'synthesizeWithCallback'`：把 Task 1 的 `internal` 改为 `public`，重跑本步。

- [ ] **Step 3: 真机运行 Spike A**

Run:
```powershell
$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'
.\gradlew.bat :app:connectedAppDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=io.legado.app.help.readaloud.playback.PiperStreamingSpikeTest
```
Expected: 测试通过；若 `crossSentenceCallbackGranularity` 失败会显示实际回调次数。

- [ ] **Step 4: 抓日志并记录数据**

Run: `adb logcat -d -s PiperSpike > docs/superpowers/plans/piper-spike-a-log.txt`
Expected: 文件含 `cross ...`、`single ...`、`abort ...` 三行（模型、回调次数、首块时刻、样本数）。

- [ ] **Step 5: 按需提交（用户要求时）**

```bash
git add app/src/androidTest/java/io/legado/app/help/readaloud/playback/PiperStreamingSpikeTest.kt
git commit -m "test(piper): spike callback granularity on device"
```

---

### Task 3: Spike A 结论判定（决定是否做 Spike B）

**Files:** 无（读 Task 2 的日志）

> **结论（2026-12-09，模拟器）：** 跨句 callbacks=4、首块=47ms、sum=returned=64640；单句 callbacks=2、首块=70ms；中止 callbacks=1、partial=首块 13608。满足第 1 行判据 → **做 Task 4（Spike B）**。详见 spec §12。

- [x] **Step 1: 对照判据**

看 `piper-spike-a-log.txt`：

| 现象 | 结论 | 下一步 |
|---|---|---|
| `cross callbacks >= 2` 且 `first` 明显小于总耗时，`streamed == full` | 回调按句、多块，流式对多句 cue 有收益 | 做 Task 4（Spike B） |
| `single callbacks == 1` | 单句 cue 只有一次回调，方案 A 对“单句首声”无收益 | 跳到 Task 6，选方案 C |
| `abort callbacks == 1` 且 `partial > 0` | 回调可中止 | 记录，实现阶段注意取消语义 |

- [ ] **Step 2: 把结论写进 spec 末尾**

在 `docs/superpowers/specs/2026-12-09-piper-streaming-spike-design.md` 末尾追加一小节：

```markdown
## 12. Spike A 实测结论（YYYY-MM-DD）
- 模型：<modelKey>
- 跨句：callbacks=<n>，首块=<x>ms，streamed=<n>，full=<n>
- 单句：callbacks=<n>，首块=<x>ms
- 中止：callbacks=<n>，partial=<n>
- 判定：<做 Spike B / 转方案 C>
```

- [ ] **Step 3: 若判据为“转方案 C”**

停止本计划，跳到 Task 6。

---

### Task 4: Spike B — ExoPlayer 播放未知长度增量 WAV（条件任务）

> 仅当 Task 3 判定“做 Spike B”时执行。

> **执行偏差（2026-12-09）：** Media3 1.8.0 无 `setExtractorsFactory`，改用 `ProgressiveMediaSource.Factory(dsFactory, WavExtractor.FACTORY)`；回调改用 `StreamingCallback` 且返回 1 继续；另加 `exoPlayerPlaysFiniteWav` 有限长度对照。

**Files:**
- Create: `app/src/androidTest/java/io/legado/app/help/readaloud/playback/ExoPlayerGrowingWavSpikeTest.kt`

- [ ] **Step 1: 写 Spike B 测试**

创建 `ExoPlayerGrowingWavSpikeTest.kt`：

```kotlin
package io.legado.app.help.readaloud.playback

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.wav.WavExtractor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 临时 Spike B：验证 ExoPlayer 能否播放“未知长度 WAV 头 + 增量 PCM16”。
 * 验证后删除，不合并。
 */
@RunWith(AndroidJUnit4::class)
class ExoPlayerGrowingWavSpikeTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val tag = "PiperSpike"

    private class PipedDataSource(
        private val input: PipedInputStream,
        private val uri: Uri,
    ) : BaseDataSource(true) {

        private var opened = false

        override fun open(dataSpec: DataSpec): Long {
            opened = true
            transferStarted(dataSpec)
            return C.LENGTH_UNSET.toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (!opened) return C.RESULT_END_OF_INPUT
            val n = input.read(buffer, offset, length)
            if (n == -1) return C.RESULT_END_OF_INPUT
            bytesTransferred(n)
            return n
        }

        override fun getUri(): Uri = uri

        override fun close() {
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }

    private fun streamingWavHeader(sampleRate: Int): ByteArray {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(0xFFFFFFFF.toInt())
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1)
            .putInt(sampleRate).putInt(sampleRate * 2)
            .putShort(2).putShort(16)
        header.put("data".toByteArray()).putInt(0xFFFFFFFF.toInt())
        return header.array()
    }

    private fun floatToPcm16(samples: FloatArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) {
            buf.putShort((s.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort())
        }
        return out
    }

    @Test
    fun exoPlayerPlaysGrowingWav() {
        val engine = PiperEngine(context, PiperModelManager.MODELS.first().key)
        val sampleRate = engine.sampleRate()
        val text = "你好，世界。今天天气不错。"

        val pipedOut = PipedOutputStream()
        val pipedIn = PipedInputStream(pipedOut, 64 * 1024)
        val uri = Uri.parse("piper-stream://spike")

        val producer = thread(name = "piper-spike-producer") {
            try {
                pipedOut.write(streamingWavHeader(sampleRate))
                pipedOut.flush()
                engine.synthesizeWithCallback(text, 1f) { chunk ->
                    pipedOut.write(floatToPcm16(chunk))
                    pipedOut.flush()
                    0
                }
            } catch (e: Throwable) {
                Log.e(tag, "producer failed: ${e.localizedMessage}", e)
            } finally {
                runCatching { pipedOut.close() }
            }
        }

        val done = CountDownLatch(1)
        var error: PlaybackException? = null
        var player: ExoPlayer? = null
        val start = SystemClock.elapsedRealtime()
        var firstPlayingAt = -1L

        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val p = ExoPlayer.Builder(context).build()
            player = p
            p.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isPlaying && firstPlayingAt < 0) {
                        firstPlayingAt = SystemClock.elapsedRealtime() - start
                        Log.i(tag, "firstPlaying at=${firstPlayingAt}ms")
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    Log.i(tag, "playbackState=$playbackState")
                    if (playbackState == Player.STATE_ENDED) {
                        done.countDown()
                    }
                }

                override fun onPlayerError(e: PlaybackException) {
                    error = e
                    Log.e(tag, "player error: ${e.errorCodeName}", e)
                    done.countDown()
                }
            })
            val dataSourceFactory = DataSource.Factory { PipedDataSource(pipedIn, uri) }
            val mediaSource = ProgressiveMediaSource.Factory(dataSourceFactory)
                .setExtractorsFactory(WavExtractor.Factory())
                .createMediaSource(MediaItem.fromUri(uri))
            p.setMediaSource(mediaSource)
            p.prepare()
            p.play()
        }

        val finished = done.await(60, TimeUnit.SECONDS)
        Log.i(tag, "spikeB finished=$finished error=$error firstPlaying=${firstPlayingAt}ms")
        producer.join(2000)

        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            player?.release()
        }
        runCatching { pipedIn.close() }
        engine.close()

        assertTrue("playback did not finish within 60s", finished)
        assertNull("ExoPlayer error: $error", error)
    }
}
```

- [ ] **Step 2: 编译测试代码**

Run: `$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'; .\gradlew.bat :app:compileAppDebugAndroidTestKotlin`
Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 3: 真机运行 Spike B**

Run:
```powershell
$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'
.\gradlew.bat :app:connectedAppDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=io.legado.app.help.readaloud.playback.ExoPlayerGrowingWavSpikeTest
```
Expected: 测试通过（到达 `STATE_ENDED`，无 error）。

- [ ] **Step 4: 人工听感 + 记录**

听真机输出；Run: `adb logcat -d -s PiperSpike > docs/superpowers/plans/piper-spike-b-log.txt`
记录：`firstPlaying`、`playbackState` 序列、是否连续无爆音/截断。

- [ ] **Step 5: 按需提交（用户要求时）**

```bash
git add app/src/androidTest/java/io/legado/app/help/readaloud/playback/ExoPlayerGrowingWavSpikeTest.kt
git commit -m "test(piper): spike ExoPlayer incremental wav playback"
```

---

### Task 5: Spike B 结论判定

**Files:** 无（读 Task 4 日志 + 听感）

> **结论（2026-12-09）：** 未知长度 `0xFFFFFFFF` → `states=[2,3]`、60s 未 ENDED、无 error；有限长度对照 → `states=[2,3,4]`、ENDED。→ **方案 A 不可行，采用方案 C**（见 spec §13）。

- [ ] **Step 1: 判定**

| 现象 | 结论 |
|---|---|
| `STATE_ENDED` 且无 error、`firstPlaying` 明显早于整句合成、听感连续 | 方案 A（ExoPlayer 流式）可行 |
| 出现 `PlaybackException` / 卡在 BUFFERING / 只播一段 / 爆音截断 | 方案 A 不可行，转方案 C |

- [ ] **Step 2: 追加 spec 结论**

在 spec 末尾追加：

```markdown
## 13. Spike B 实测结论（YYYY-MM-DD）
- 结果：<STATE_ENDED / 失败>
- firstPlaying=<x>ms，playbackState 序列=<...>
- 人工听感：<连续 / 爆音 / 截断>
- 方案选择：<A / C>
```

---

### Task 6: 收尾与移交

**Files:**
- Modify: `docs/superpowers/specs/2026-12-09-piper-streaming-spike-design.md`（结论）
- Delete（或保留但标注临时）：两个 spikes 测试文件

> **状态（2026-12-09）：** 结论已写入 spec §12/§13，主计划 Phase 3 已加结论行。临时 spike 文件**暂时保留**（均在 `androidTest`，文件头已标“临时，不合并”），待用户决定删除或保留。下一步：按方案 C 另出 Phase 3 实现计划。

- [ ] **Step 1: 决定方案并记录**

根据 Task 3/5，把最终方案写进 spec（第 12/13 节已含），并在 `docs/superpowers/plans/2026-12-09-piper-tts-optimization.md` 的 Phase 3 标题下加一行：

```markdown
> **Spike 结论（YYYY-MM-DD）：采用方案 <A/C/B>，见 `docs/superpowers/specs/2026-12-09-piper-streaming-spike-design.md` §12/§13。**
```

- [ ] **Step 2: 处理临时代码（二选一）**

- 若用户要保留桥接供实现用：仅保留 `PiperEngine.synthesizeWithCallback`，删除两个 spikes 测试文件。
- 若用户要彻底清理：

```bash
Remove-Item app/src/androidTest/java/io/legado/app/help/readaloud/playback/PiperStreamingSpikeTest.kt
Remove-Item app/src/androidTest/java/io/legado/app/help/readaloud/playback/ExoPlayerGrowingWavSpikeTest.kt
```
并删除 `PiperEngine.synthesizeWithCallback`。

- [ ] **Step 3: 编译收尾**

Run: `$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'; .\gradlew.bat :app:compileAppDebugKotlin`
Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 4: 按需提交（用户要求时）**

```bash
git add -A
git commit -m "chore(piper): record streaming spike decision"
```

---

## 验证命令速查

```powershell
$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'

# 主代码编译
.\gradlew.bat :app:compileAppDebugKotlin

# 测试代码编译
.\gradlew.bat :app:compileAppDebugAndroidTestKotlin

# 真机跑单个 spike
.\gradlew.bat :app:connectedAppDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=io.legado.app.help.readaloud.playback.PiperStreamingSpikeTest
.\gradlew.bat :app:connectedAppDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=io.legado.app.help.readaloud.playback.ExoPlayerGrowingWavSpikeTest

# 日志
adb logcat -d -s PiperSpike
```

## 风险与回滚

| 风险 | 缓解 |
|---|---|
| `generateWithCallback` 参数名/可见性不符 | 用位置参数；`internal` 不行改 `public` |
| 真机无连接导致 connected 测试失败 | 先 `adb devices` 确认；无设备则暂停在 Task 2 Step 3 |
| ExoPlayer 对 `0xFFFFFFFF` 长度处理不同 | `WavExtractor` 已显式指定；失败即转方案 C，不硬扛 |
| spike 代码误入主干 | 文件头标注“临时，不合并”；Task 6 删除；默认不提交 |
| 资产缺失导致初始化崩溃 | 确认 `assets/piper/*` 存在再跑 |
