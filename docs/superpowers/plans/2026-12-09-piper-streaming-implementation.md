# Piper 首块优先流式播放（方案 C）实现计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 本地 Piper 朗读时，首个段落按 `generateWithCallback` 的回调块逐块落盘并立即入队播放，把首声延迟从「整段合成」降到「首个回调块」。

**Architecture:** 复用已量化的 JNI 回调（Spike A：首块 47–70ms，返回 1=继续/0=停止）。回调块写成独立的**已知长度 WAV** 文件（ExoPlayer 对已知长度 WAV 可正常 `STATE_ENDED`，Spike B 对照已验证），每块一个 `MediaItem`，用 `mediaId = "cue:<i>:chunk:<k>"` 标记 cue；`onMediaItemTransition` 只在 cue 变化时推进 `nowSpeak`，同一 cue 的后续块不推进。仅对**当前待播首段且未命中缓存**的 Piper cue 启用；其余 cue 保持原有整段合成/入队。

**Tech Stack:** Kotlin 2.4 / AGP 9.2.1 / sherpa-onnx 1.13.8 AAR / Media3 1.8.0 ExoPlayer / JUnit4 / androidx.test。

**Spec:** `docs/superpowers/specs/2026-12-09-piper-streaming-spike-design.md` §12/§13

**约束与约定**
- 本仓库约定：**未明确要求不自动提交**。下列任务不含 `git commit`，完成一组后由用户决定。
- 仅改本地 Piper 的文件播放路径（`HttpReadAloudService.downloadAndPlayAudios`）。云端/系统流式路径（`downloadAndPlayAudiosStream`）不动。
- 不启用流式的场景（回退原行为）：多角色 `playbackQueue` 非空、`ttsParagraphInterval > 0`、非 Piper、空文本、整段缓存已存在。
- 首段流式期间，进度条按 cue 粒度更新（不逐字），见 Task 3；Phase 5 再细化。

---

## 文件结构

- Create: `app/src/main/java/io/legado/app/help/readaloud/playback/WavCodec.kt`
  - 纯函数：float32→PCM16、PCM16→WAV 头。可 JVM 单测。
- Create: `app/src/test/java/io/legado/app/help/readaloud/playback/WavCodecTest.kt`
- Create: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperChunkCallback.java`
  - JNI 要求 `invoke([F)Ljava/lang/Integer;`；Kotlin lambda 不匹配（Spike A 实测）。
- Create: `app/src/main/java/io/legado/app/help/readaloud/playback/PlaybackMediaTags.kt`
  - `mediaId` 编解码：`cue:<cueIndex>:chunk:<chunkIndex>`。
- Create: `app/src/test/java/io/legado/app/help/readaloud/playback/PlaybackMediaTagsTest.kt`
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperTtsFileSynthesizer.kt`
  - 新增 `synthesizeStreaming(...)`；改用 `WavCodec`。
- Modify: `app/proguard-rules.pro`
  - 保留 `PiperChunkCallback`（R8 会改名/裁剪 `invoke`，否则 release 闪退）。
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperEngine.kt`
  - 把 `synthesizeWithCallback` 注释从「临时 Spike」改为正式用途（逻辑不变）。
- Modify: `app/src/main/java/io/legado/app/service/HttpReadAloudService.kt`
  - mediaId 标记、transition 映射、首段流式入队、清理。
- Create: `app/src/androidTest/java/io/legado/app/help/readaloud/playback/PiperStreamingSynthesizerTest.kt`
  - 模拟器验证：多块、WAV 合法、合并缓存文件大小、ExoPlayer 播放块列表到 `STATE_ENDED`。

---

### Task 1: 提取 WAV 编解码（TDD）

**Files:**
- Create: `app/src/main/java/io/legado/app/help/readaloud/playback/WavCodec.kt`
- Create: `app/src/test/java/io/legado/app/help/readaloud/playback/WavCodecTest.kt`

- [ ] **Step 1: 写失败测试**

```kotlin
package io.legado.app.help.readaloud.playback

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WavCodecTest {

    @Test
    fun floatToPcm16_clampsAndLittleEndian() {
        val pcm = WavCodec.floatToPcm16(floatArrayOf(0f, 1f, -1f, 2f, -2f))
        val buf = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0, buf.short.toInt())
        assertEquals(Short.MAX_VALUE.toInt(), buf.short.toInt())
        assertEquals((-Short.MAX_VALUE).toInt(), buf.short.toInt())
        assertEquals(Short.MAX_VALUE.toInt(), buf.short.toInt())
        assertEquals((-Short.MAX_VALUE).toInt(), buf.short.toInt())
    }

    @Test
    fun pcm16ToWav_writesValidHeaderAndPayload() {
        val pcm = byteArrayOf(1, 2, 3, 4)
        val wav = WavCodec.pcm16ToWav(pcm, 22050)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
        val buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + pcm.size, buf.getInt(4))
        assertEquals(16, buf.getInt(16))
        assertEquals(1, buf.getShort(20).toInt())
        assertEquals(1, buf.getShort(22).toInt())
        assertEquals(22050, buf.getInt(24))
        assertEquals(22050 * 2, buf.getInt(28))
        assertEquals(2, buf.getShort(32).toInt())
        assertEquals(16, buf.getShort(34).toInt())
        assertEquals(pcm.size, buf.getInt(40))
        assertArrayEquals(pcm, wav.copyOfRange(44, wav.size))
    }
}
```

- [ ] **Step 2: 运行确认失败**

Run: `$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'; .\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.WavCodecTest"`
Expected: FAIL（`WavCodec` 未定义）。

- [ ] **Step 3: 实现 `WavCodec`**

```kotlin
package io.legado.app.help.readaloud.playback

import java.nio.ByteBuffer
import java.nio.ByteOrder

object WavCodec {

    const val WAV_HEADER_SIZE = 44

    fun floatToPcm16(samples: FloatArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) {
            val v = (s.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt()
            buf.putShort(v.toShort())
        }
        return out
    }

    fun pcm16ToWav(pcm: ByteArray, sampleRate: Int): ByteArray {
        val out = ByteBuffer.allocate(WAV_HEADER_SIZE + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        out.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray())
        out.put("fmt ".toByteArray()).putInt(16)
            .putShort(1.toShort()).putShort(1.toShort())
            .putInt(sampleRate).putInt(sampleRate * 2)
            .putShort(2.toShort()).putShort(16.toShort())
        out.put("data".toByteArray()).putInt(pcm.size).put(pcm)
        return out.array()
    }
}
```

- [ ] **Step 4: 运行确认通过**

Run: `$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'; .\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.WavCodecTest"`
Expected: PASS（2 tests）。

---

### Task 2: JNI 回调适配器 + 流式合成

**Files:**
- Create: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperChunkCallback.java`
- Modify: `app/proguard-rules.pro`
- Create: `app/src/main/java/io/legado/app/help/readaloud/playback/PlaybackMediaTags.kt`
- Create: `app/src/test/java/io/legado/app/help/readaloud/playback/PlaybackMediaTagsTest.kt`
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperTtsFileSynthesizer.kt`
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperEngine.kt`

- [ ] **Step 1: 写 `PiperChunkCallback.java`**

```java
package io.legado.app.help.readaloud.playback;

import kotlin.jvm.functions.Function1;

/**
 * sherpa-onnx JNI 以 "([F)Ljava/lang/Integer;" 查找回调方法；
 * Kotlin lambda 生成的是 invoke([F)I / invoke(Object)Object，会触发 NoSuchMethodError。
 * 该类保证存在返回装箱 Integer 的 invoke(float[])。
 */
public final class PiperChunkCallback implements Function1<float[], Integer> {

    public interface Sink {
        int onChunk(float[] samples);
    }

    private final Sink sink;

    public PiperChunkCallback(Sink sink) {
        this.sink = sink;
    }

    @Override
    public Integer invoke(float[] samples) {
        return sink.onChunk(samples);
    }
}
```

- [ ] **Step 2: 加 R8 keep 规则**

在 `app/proguard-rules.pro` 的 sherpa-onnx keep 规则（约 155–161 行）后追加：

```proguard
# Piper 流式回调：JNI 按字面名 "invoke" 反射查找，R8 不得改名/裁剪
-keep class io.legado.app.help.readaloud.playback.PiperChunkCallback { *; }
-keepclassmembers class io.legado.app.help.readaloud.playback.PiperChunkCallback {
    public java.lang.Integer invoke(float[]);
}
```

- [ ] **Step 3: 写 `PlaybackMediaTags` 失败测试**

```kotlin
package io.legado.app.help.readaloud.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackMediaTagsTest {

    @Test
    fun formatParseRoundTrip() {
        val id = PlaybackMediaTags.format(3, 7)
        assertEquals("cue:3:chunk:7", id)
        assertEquals(PlaybackMediaTags.Tag(3, 7), PlaybackMediaTags.parse(id))
    }

    @Test
    fun parseRejectsInvalid() {
        assertNull(PlaybackMediaTags.parse(null))
        assertNull(PlaybackMediaTags.parse(""))
        assertNull(PlaybackMediaTags.parse("x:1:chunk:2"))
        assertNull(PlaybackMediaTags.parse("cue:a:chunk:2"))
        assertNull(PlaybackMediaTags.parse("cue:1:chunk:b"))
        assertNull(PlaybackMediaTags.parse("cue:1"))
    }
}
```

- [ ] **Step 4: 运行确认失败**

Run: `$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'; .\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.PlaybackMediaTagsTest"`
Expected: FAIL（未定义）。

- [ ] **Step 5: 实现 `PlaybackMediaTags`**

```kotlin
package io.legado.app.help.readaloud.playback

object PlaybackMediaTags {

    private const val PREFIX = "cue:"
    private const val SEP = ":chunk:"

    data class Tag(val cueIndex: Int, val chunkIndex: Int)

    fun format(cueIndex: Int, chunkIndex: Int): String = "$PREFIX$cueIndex$SEP$chunkIndex"

    fun parse(mediaId: String?): Tag? {
        val id = mediaId ?: return null
        if (!id.startsWith(PREFIX)) return null
        val body = id.substring(PREFIX.length)
        val idx = body.indexOf(SEP)
        if (idx <= 0) return null
        val cueIndex = body.substring(0, idx).toIntOrNull() ?: return null
        val chunkIndex = body.substring(idx + SEP.length).toIntOrNull() ?: return null
        if (cueIndex < 0 || chunkIndex < 0) return null
        return Tag(cueIndex, chunkIndex)
    }
}
```

- [ ] **Step 6: 运行标签测试**

Run: `$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'; .\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.PlaybackMediaTagsTest"`
Expected: PASS（2 tests）。

- [ ] **Step 7: 给 `PiperTtsFileSynthesizer` 加 `synthesizeStreaming`，并改用 `WavCodec`**

把 `PiperTtsFileSynthesizer.kt` 的 `floatToPcm16`/`pcm16ToWav` 私有方法删除，调用点改为 `WavCodec.floatToPcm16(...)` / `WavCodec.pcm16ToWav(...)`；在 `synthesize(...)` 之后新增：

```kotlin
    /**
     * 流式合成：每个回调块写成独立 WAV（已知长度），并合并写入完整缓存文件。
     * onChunk 在 IO 线程同步回调，必须快速返回（通常投递到队列即可）。
     * 返回 true 表示至少产出一个块且完整缓存写成功。
     */
    suspend fun synthesizeStreaming(
        text: String,
        speed: Float,
        modelKey: String,
        chunkDir: File,
        fullOutput: File,
        onChunk: (index: Int, file: File) -> Unit,
    ): Boolean = semaphore.withPermit {
        withContext(Dispatchers.IO) {
            PiperEnginePool.withEngine(appContext, modelKey) { engine ->
                runCatching {
                    chunkDir.mkdirs()
                    val sampleRate = engine.sampleRate()
                    val merged = java.io.ByteArrayOutputStream()
                    var index = 0
                    val callback = PiperChunkCallback { samples ->
                        try {
                            val pcm = WavCodec.floatToPcm16(samples)
                            val chunkFile = File(chunkDir, "chunk_${index}.wav")
                            chunkFile.writeBytes(WavCodec.pcm16ToWav(pcm, sampleRate))
                            merged.write(pcm)
                            val current = index
                            index++
                            onChunk(current, chunkFile)
                            1
                        } catch (t: Throwable) {
                            AppLog.put("PiperStreaming chunk failed: ${t.localizedMessage}", t)
                            0
                        }
                    }
                    engine.synthesizeWithCallback(text, speed, callback)
                    if (index <= 0) {
                        return@runCatching false
                    }
                    fullOutput.parentFile?.mkdirs()
                    fullOutput.writeBytes(WavCodec.pcm16ToWav(merged.toByteArray(), sampleRate))
                    merged.size() > 0
                }.getOrElse {
                    AppLog.put("PiperStreaming failed: ${it.localizedMessage}", it)
                    false
                }
            } ?: false
        }
    }
```

- [ ] **Step 8: 更新 `PiperEngine` 注释**

`PiperEngine.kt` 中 `synthesizeWithCallback` 的注释改为：

```kotlin
    /**
     * 流式合成，逐块回调 PCM（float32）。
     * 回调返回 1 继续，0 中止并返回已生成部分（JNI 语义，已实测）。
     */
```

- [ ] **Step 9: 编译验证**

Run: `$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'; .\gradlew.bat :app:compileAppDebugKotlin`
Expected: `BUILD SUCCESSFUL`。

---

### Task 3: mediaId 标记 + 过渡映射（行为中性）

**Files:**
- Modify: `app/src/main/java/io/legado/app/service/HttpReadAloudService.kt`

> 本任务对“一个 cue 一个 item”的现有路径行为不变；只是给文件路径的 item 打 `cue:<i>:chunk:0`，并让 `onMediaItemTransition` 能识别。

- [ ] **Step 1: 文件路径入队加 mediaId**

在 `downloadAndPlayAudios()`（约 306 行）把：

```kotlin
val mediaItem = MediaItem.fromUri(Uri.fromFile(file))
```

改为：

```kotlin
val mediaItem = MediaItem.Builder()
    .setUri(Uri.fromFile(file))
    .setMediaId(PlaybackMediaTags.format(index, 0))
    .build()
```

- [ ] **Step 2: 重写 `onMediaItemTransition`（约 1234 行）**

```kotlin
    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) return
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
            playErrorNo = 0
        }
        val tag = PlaybackMediaTags.parse(mediaItem?.mediaId)
        if (tag == null) {
            // 云端/系统流式路径未打标：保持旧行为
            updateNextPos(naturalCompletion = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        } else if (tag.cueIndex != nowSpeak) {
            val natural = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
            if (!playbackQueue.isEmpty) {
                playbackQueue.cues.getOrNull(tag.cueIndex)?.let {
                    moveToPlaybackCursor(ReadAloudPlaybackCursor(tag.cueIndex, 0))
                }
            } else if (tag.cueIndex == nowSpeak + 1) {
                updateNextPos(naturalCompletion = natural)
            } else {
                nowSpeak = tag.cueIndex.coerceIn(0, contentList.lastIndex)
                paragraphStartPos = 0
                readAloudNumber = contentList.take(nowSpeak).sumOf { it.length + 1 }
            }
        }
        upPlayPos()
        upMediaMetadata(showContent = true)
    }
```

- [ ] **Step 3: 编译验证**

Run: `$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'; .\gradlew.bat :app:compileAppDebugKotlin`
Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 4: 回归说明**

回到真机/模拟器手动播放一段（非首段流式，因为 Task 4 未上）：应仍能正常逐段推进章节；`nowSpeak` 不重复/不漏进。

---

### Task 4: 首段流式入队 + 缓存合并 + 清理

**Files:**
- Modify: `app/src/main/java/io/legado/app/service/HttpReadAloudService.kt`

- [ ] **Step 1: 增加字段**

在 `HttpReadAloudService` 字段区（`preDownloadJob` 附近）加入：

```kotlin
    @Volatile
    private var streamedCueIndex: Int = -1
    private val streamChunkDirs = java.util.concurrent.ConcurrentHashMap<Int, File>()
```

- [ ] **Step 2: 用下面内容替换 `downloadAndPlayAudios()`（约 242–335 行）**

```kotlin
    private fun downloadAndPlayAudios() {
        exoPlayer.clearMediaItems()
        downloadTask?.cancel()
        preDownloadJob?.cancel()
        cleanupStreamChunkDirs()
        downloadTask = execute {
            downloadTaskActiveLock.withLock {
                ensureActive()
                val httpTts = ReadAloud.httpTTS ?: throw NoStackTraceException("tts is null")
                val firstIndex = nowSpeak.coerceAtLeast(0)
                val firstStream = prepareFirstCueStreamingCandidate(firstIndex, httpTts)
                if (firstStream != null) {
                    streamFirstCue(firstStream)
                    synthesizeAndEnqueueRemaining(firstIndex + 1, httpTts)
                } else {
                    synthesizeAndEnqueueRemaining(firstIndex, httpTts)
                }
                // 当前章所有 cue 已合成完毕，再启动后续章节预合成。
                launchPreDownload(httpTts)
            }
        }.onError {
            AppLog.put("朗读下载出错\n${it.localizedMessage}", it, true)
        }
    }

    private data class FirstCueStream(
        val cueIndex: Int,
        val text: String,
        val speakText: String,
        val voice: ReadAloudVoice,
        val fileName: String,
        val cacheFile: File,
    )

    private fun cuePlaybackText(index: Int): String {
        val content = contentList.getOrNull(index) ?: return ""
        return if (index == nowSpeak && paragraphStartPos > 0) {
            content.substring(paragraphStartPos.coerceIn(0, content.length))
        } else {
            content
        }
    }

    private fun prepareFirstCueStreamingCandidate(
        index: Int,
        httpTts: HttpTTS,
    ): FirstCueStream? {
        if (index !in contentList.indices) return null
        if (playbackQueue.isNotEmpty) return null
        if (readAloudSettings.ttsParagraphInterval > 0) return null
        val text = cuePlaybackText(index)
        val speakText = text.replace(AppPattern.notReadAloudRegex, "")
        if (speakText.isEmpty()) return null
        val voice = voiceForCue(playbackQueue, index, httpTts)
        if (voice.engineType != ReadAloudVoice.ENGINE_PIPER) return null
        val sourceKey = sourceKeyForCue(voice, playbackQueue.cues.getOrNull(index), httpTts)
        val fileName = md5SpeakFileName(text, sourceKey = sourceKey)
        val cacheFile = getSpeakFileAsMd5(fileName)
        if (cacheFile.isFile && cacheFile.length() > WAV_HEADER_SIZE) return null
        return FirstCueStream(index, text, speakText, voice, fileName, cacheFile)
    }

    private suspend fun CoroutineScope.streamFirstCue(stream: FirstCueStream) {
        streamedCueIndex = stream.cueIndex
        val chunkDir = File(File(cacheDir, "piper_stream"), "${stream.cueIndex}_${System.nanoTime()}")
        streamChunkDirs[stream.cueIndex] = chunkDir
        val speed = if (readAloudSettings.ttsFollowSys) 1f
        else (readAloudSettings.ttsSpeechRate + 5) / 10f
        val modelKey = stream.voice.engineId
            .takeIf { PiperModelManager.isSupported(it) }
            ?: PiperModelManager.MODELS.first().key
        val channel = Channel<Pair<Int, File>>(Channel.UNLIMITED)
        var emitted = 0
        val consumer = launch(Main) {
            for ((chunkIndex, file) in channel) {
                emitted = chunkIndex + 1
                val item = MediaItem.Builder()
                    .setUri(Uri.fromFile(file))
                    .setMediaId(PlaybackMediaTags.format(stream.cueIndex, chunkIndex))
                    .build()
                if (chunkIndex == 0 && exoPlayer.mediaItemCount == 0) {
                    exoPlayer.setMediaItem(item)
                    if (!pause) exoPlayer.prepare()
                } else {
                    exoPlayer.addMediaItem(item)
                }
            }
        }
        val ok = piperTtsFileSynthesizer.synthesizeStreaming(
            text = stream.speakText,
            speed = speed,
            modelKey = modelKey,
            chunkDir = chunkDir,
            fullOutput = stream.cacheFile,
        ) { chunkIndex, file ->
            channel.trySend(chunkIndex to file)
        }
        channel.close()
        consumer.join()
        if (emitted == 0) {
            // 流式失败或空音频：落一个无声文件兜底，保证队列有项可推进。
            createSilentSound(stream.fileName)
            val silent = MediaItem.Builder()
                .setUri(Uri.fromFile(getSpeakFileAsMd5(stream.fileName)))
                .setMediaId(PlaybackMediaTags.format(stream.cueIndex, 0))
                .build()
            withContext(Main) {
                if (exoPlayer.mediaItemCount == 0) {
                    exoPlayer.setMediaItem(silent)
                    if (!pause) exoPlayer.prepare()
                } else {
                    exoPlayer.addMediaItem(silent)
                }
            }
        }
        if (ok) {
            writeTextIndexEntry(stream.fileName, stream.speakText)
        }
    }

    private suspend fun CoroutineScope.synthesizeAndEnqueueRemaining(fromIndex: Int, httpTts: HttpTTS) {
        if (fromIndex > contentList.lastIndex) return
        val ready = (fromIndex..contentList.lastIndex).associateWith {
            CompletableDeferred<Unit>()
        }
        val filesReady = ConcurrentHashMap<Int, File>()
        val synthesizeJobs = (fromIndex..contentList.lastIndex).map { pendingIndex ->
            async {
                ensureActive()
                val content = contentList[pendingIndex]
                val text = cuePlaybackText(pendingIndex)
                val routedVoice = voiceForCue(playbackQueue, pendingIndex, httpTts)
                val cue = playbackQueue.cues.getOrNull(pendingIndex)
                val speakText = text.replace(AppPattern.notReadAloudRegex, "")
                if (speakText.isEmpty()) {
                    val sourceKey = sourceKeyForCue(routedVoice, cue, httpTts)
                    createSilentSound(md5SpeakFileName(text, sourceKey = sourceKey))
                } else if (!synthesizeSingleCueWithRetry(
                        routedVoice, cue, text,
                        textChapter = baseTextChapter(), httpTts = httpTts,
                    )
                ) {
                    val sourceKey = sourceKeyForCue(routedVoice, cue, httpTts)
                    createSilentSound(md5SpeakFileName(text, sourceKey = sourceKey))
                    AppLog.putDebug("HttpTTS段落合成失败: $text")
                }
                val sourceKey = sourceKeyForCue(routedVoice, cue, httpTts)
                val fileName = md5SpeakFileName(text, sourceKey = sourceKey)
                filesReady[pendingIndex] = getSpeakFileAsMd5(fileName)
                ready[pendingIndex]?.complete(Unit)
            }
        }

        for (index in fromIndex..contentList.lastIndex) {
            ensureActive()
            ready[index]?.await()
            val file = filesReady[index] ?: getSpeakFileAsMd5(
                md5SpeakFileName(
                    cuePlaybackText(index),
                    sourceKey = sourceKeyForCue(
                        voiceForCue(playbackQueue, index, httpTts), cue = null, httpTts = httpTts,
                    ),
                )
            )
            val mediaItem = MediaItem.Builder()
                .setUri(Uri.fromFile(file))
                .setMediaId(PlaybackMediaTags.format(index, 0))
                .build()
            launch(Main) {
                if (readAloudSettings.ttsParagraphInterval > 0) {
                    if (index == nowSpeak && exoPlayer.mediaItemCount == 0) {
                        exoPlayer.setMediaItem(mediaItem)
                        if (!pause) exoPlayer.prepare()
                    }
                } else {
                    if (exoPlayer.mediaItemCount == 0) {
                        exoPlayer.setMediaItem(mediaItem)
                        if (!pause) exoPlayer.prepare()
                    } else {
                        exoPlayer.addMediaItem(mediaItem)
                    }
                }
            }
        }
        synthesizeJobs.forEach { it.join() }
    }

    private fun cleanupStreamChunkDirs() {
        streamChunkDirs.values.forEach { runCatching { it.deleteRecursively() } }
        streamChunkDirs.clear()
        streamedCueIndex = -1
    }
```

> 说明：`streamFirstCue` 会**先**把首段所有块按序入队并返回；随后 `synthesizeAndEnqueueRemaining` 才入队后续 cue，保证播放顺序。
>
> 两个新函数声明为 `CoroutineScope` 扩展，因为内部要用 `async`/`launch(Main)`；在 `execute { downloadTaskActiveLock.withLock { ... } }` 内调用时，`this` 即该 CoroutineScope。若编译报缺少符号，补 `import kotlinx.coroutines.CoroutineScope` 与 `import kotlinx.coroutines.withContext`。

- [ ] **Step 3: `upPlayPos` 对首段流式做 cue 粒度更新**

在 `upPlayPos()` 的协程体开头（`if (exoPlayer.duration <= 0)` 之前）加入：

```kotlin
            if (nowSpeak == streamedCueIndex) {
                upTtsProgress(readAloudNumber + 1)
                return@launch
            }
```

- [ ] **Step 4: 清理临时块**

在 `onDestroy()` 的 `super.onDestroy()` 后、`removeCacheFile()` 前加入 `cleanupStreamChunkDirs()`：

```kotlin
    override fun onDestroy() {
        super.onDestroy()
        cleanupStreamChunkDirs()
        downloadTask?.cancel()
        preDownloadJob?.cancel()
        exoPlayer.release()
        cache.release()
        Coroutine.async {
            systemTtsFileSynthesizer.close()
            piperTtsFileSynthesizer.close()
            removeCacheFile()
        }
    }
```

- [ ] **Step 5: 编译验证**

Run: `$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'; .\gradlew.bat :app:compileAppDebugKotlin`
Expected: `BUILD SUCCESSFUL`。若报缺少 import，按现有文件已有 import 补 `java.io.File`/`java.util.concurrent.ConcurrentHashMap`（本文件已用 `File`/`ConcurrentHashMap`）。

---

### Task 5: 验证（单测 + 模拟器 + 真机冒烟）

**Files:**
- Create: `app/src/androidTest/java/io/legado/app/help/readaloud/playback/PiperStreamingSynthesizerTest.kt`

- [ ] **Step 1: 写模拟器验证用例**

```kotlin
package io.legado.app.help.readaloud.playback

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.wav.WavExtractor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class PiperStreamingSynthesizerTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val tag = "PiperSpike"

    @Test
    fun streamingProducesChunksAndPlaysToEnd() {
        val text = "你好，世界。今天天气不错。"
        val modelKey = PiperModelManager.MODELS.first().key
        val chunkDir = File(context.cacheDir, "piper_stream_test_${System.nanoTime()}")
        val fullOutput = File(context.cacheDir, "piper_stream_test_full.wav")
        val chunks = mutableListOf<File>()
        val synthesizer = PiperTtsFileSynthesizer(context)
        val ok = kotlinx.coroutines.runBlocking {
            synthesizer.synthesizeStreaming(
                text = text,
                speed = 1f,
                modelKey = modelKey,
                chunkDir = chunkDir,
                fullOutput = fullOutput,
            ) { _, file -> chunks += file }
        }
        Log.i(tag, "chunks=${chunks.map { it.length() }} full=${fullOutput.length()} ok=$ok")
        assertTrue("synthesis ok", ok)
        assertTrue("chunks >= 2, was ${chunks.size}", chunks.size >= 2)
        chunks.forEach { assertTrue(it.length() > 44L) }
        assertTrue(fullOutput.length() > 44L)

        val done = CountDownLatch(1)
        var error: PlaybackException? = null
        val player = ExoPlayer.Builder(context).build()
        val items = chunks.map { file ->
            MediaItem.Builder().setUri(Uri.fromFile(file)).build()
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            player.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED) done.countDown()
                }

                override fun onPlayerError(e: PlaybackException) {
                    error = e
                    done.countDown()
                }
            })
            val factory = DataSource.Factory { FileDataSource() }
            val source = ProgressiveMediaSource.Factory(factory, WavExtractor.FACTORY)
                .createMediaSource(items.first())
            player.setMediaSource(source)
            player.prepare()
            player.play()
            repeat(items.size - 1) { player.addMediaItem(items[it + 1]) }
        }
        val finished = done.await(60, TimeUnit.SECONDS)
        Log.i(tag, "play finished=$finished error=$error at=${SystemClock.elapsedRealtime()}")
        InstrumentationRegistry.getInstrumentation().runOnMainSync { player.release() }
        assertTrue("playback did not finish", finished)
        assertNull("playback error", error)
        chunkDir.deleteRecursively()
        fullOutput.delete()
    }
}
```

- [ ] **Step 2: 单测（JVM）**

Run:
```
$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'
.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.WavCodecTest" --tests "io.legado.app.help.readaloud.playback.PlaybackMediaTagsTest"
```
Expected: PASS。

- [ ] **Step 3: 编译 androidTest**

Run: `$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'; .\gradlew.bat :app:compileAppDebugAndroidTestKotlin`
Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 4: 模拟器跑流式合成用例（需 x86_64 APK）**

Run:
```
$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'
cmd /c ".\gradlew.bat :app:connectedAppDebugAndroidTest -PenableAbiSplits=false -Pandroid.testInstrumentationRunnerArguments.class=io.legado.app.help.readaloud.playback.PiperStreamingSynthesizerTest"
```
Expected: PASS；logcat `PiperSpike` 显示 `chunks=[...]`（≥2）且 `play finished=true error=null`。

- [ ] **Step 5: 真机冒烟（关键）**

安装新 debug/release 后：
1. 打开一本书，选本地 Piper 声音，从**新章节开头**开始朗读；
2. 录屏/秒表测「点播放 → 第一声」，重复 3 次取中位；
3. 确认：首段能出声、段落结束自动续播、进度/章节推进正常、暂停/继续正常、切换声音正常；
4. 听感：首段块间无爆音/截断/重复（Spike B 已知有限长度 WAV 可连续播）。

- [ ] **Step 6: release 验证 R8 keep**

Run: `cmd /c ".\gradlew.bat assembleAppRelease -Pksp.incremental=false"`（需签名与 Piper 资产齐全）
Expected: `BUILD SUCCESSFUL`；安装后首段朗读不闪退（验证 `PiperChunkCallback` keep 规则）。

---

## 风险与回滚

| 风险 | 缓解 |
|---|---|
| R8 改名/裁剪 `PiperChunkCallback.invoke` | Task 2 的 keep 规则；Spike 的 release 闪退经验 |
| 首段块间间隙/爆音 | 已知长度 WAV + 同格式连续 item；真机听感验证；必要时块间预入队提前量 |
| 首段进度条不逐字 | `streamedCueIndex` 时按 cue 粒度更新；Phase 5 细化 |
| 中途 seek 回已清理块 | 块目录仅在章节切换/销毁清理，不随 cue 过渡删除 |
| 合成空/失败 | 入队无声兜底 item，保证 `STATE_ENDED` 可推进 |
| 引擎并发 | `synthesizeStreaming` 复用 `PiperTtsFileSynthesizer` 的 `Semaphore(1)` |
| 关闭流式后行为不一致 | 所有回退分支仍走 `synthesizeAndEnqueueRemaining`，与旧逻辑等价 |

## 回滚

- 功能级：把 `prepareFirstCueStreamingCandidate` 开头改为 `return null`（一行），即回到原有整段合成路径。
- 文件级：删除 `PiperChunkCallback.java`、`WavCodec.kt`、`PlaybackMediaTags.kt` 与 `synthesizeStreaming`，恢复 `PiperTtsFileSynthesizer` 私有 WAV 方法，移除 mediaId 标记与 transition 映射。
