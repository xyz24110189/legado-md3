# Piper 朗读韵律工程（A+B+E+F）与切分回归（D）实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在不更换声学模型的前提下，为内置 Piper 朗读加入确定性「韵律层」（按标点插停顿、逐句语速、句末停顿、文本标点规范化），并把用户语速从合成阶段下沉到播放器（缓存按 1× 复用），顺带用回归测试锁定已有的同角色片段合并行为。

**Architecture:** 新增纯函数对象 `PiperProsodyRenderer`（可在 JVM 单测），负责「切子句 → 逐句定速 → 合成 → 插静音 → 拼接 PCM」。`PiperTtsFileSynthesizer` 改为调用它；`HttpReadAloudService` 负责把 role/emotion/句末停顿传入，并（F）让 Piper 合成恒定 1×、由 ExoPlayer `setPlaybackSpeed` 承担用户语速，同时把 Piper 缓存文件名与用户语速解耦。

**Tech Stack:** Kotlin, sherpa-onnx（已有）, Media3 ExoPlayer（已有）, JUnit4。

---

## 关键决策（实现前不必再确认，已定死）

1. **只影响 Piper（ENGINE_PIPER）**。系统 TTS / HTTP / 云 TTS 的合成与语速行为**完全不变**。
2. **无新增设置项、无 UI 改动**。A/B/F 对 Piper 恒定生效。
3. **首句流式（first-cue streaming）保留且不做韵律**：仍单次推理、原始音频，用于压低首声延迟；其余 cue 走韵律路径。二者缓存文件名一致（见 Task 4）。
4. **A（停顿）与用户 `ttsParagraphInterval` 不叠加**：`ttsParagraphInterval > 0` 时句末停顿传 0，交由用户间隔；其余情况按标点自动给句末停顿。
5. **F 的语速范围**：播放器语速 = `((rate+5)/10)` 并 clamp 到 `[0.5, 2.0]`（与旧 Piper 合成端 clamp 一致）。
6. **缓存失效**：Piper 缓存文件名规则改变，旧文件不再命中，由现有 `removeCacheFile()` 按时间清理，无需迁移。
7. **D 已由 `RuleBasedSpeechSegmenter.mergeAdjacent` 实现**（`RuleBasedSpeechSegmenter.kt:181`），本计划只加回归测试，不改生产代码。

---

## File Structure

**新增**
- `app/src/main/java/io/legado/app/help/readaloud/playback/PiperProsodyRenderer.kt` — 纯函数韵律层（切句/定速/静音/拼接）。
- `app/src/test/java/io/legado/app/help/readaloud/playback/PiperProsodyRendererTest.kt` — 韵律层单测。

**修改**
- `app/src/main/java/io/legado/app/help/readaloud/playback/PiperTextNormalizer.kt` — E：重复标点折叠、零宽字符清理。
- `app/src/main/java/io/legado/app/help/readaloud/playback/PiperTtsFileSynthesizer.kt` — A/B：改为调用 `PiperProsodyRenderer`，新增 role/emotion/句末停顿参数。
- `app/src/main/java/io/legado/app/service/HttpReadAloudService.kt` — A/B 调用点 + F（缓存名解耦、播放器语速）。
- `app/src/test/java/io/legado/app/help/readaloud/playback/PiperTextNormalizerTest.kt` — E 的测试。
- `app/src/test/java/io/legado/app/help/readaloud/segment/RuleBasedSpeechSegmenterTest.kt` — D 的回归测试。

---

## Task 1: E — 标点规范化（重复标点折叠 + 零宽字符）

**Files:**
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperTextNormalizer.kt`
- Test: `app/src/test/java/io/legado/app/help/readaloud/playback/PiperTextNormalizerTest.kt`

- [ ] **Step 1: 写失败测试**

在 `PiperTextNormalizerTest.kt` 的 `unsupportedSymbolsAreRemovedAndReported` 方法之后、`private fun normalize` 之前，加入：

```kotlin
    @Test
    fun repeatedPunctuationIsCollapsed() {
        assertEquals("你好！", normalize("你好！！！"))
        assertEquals("好，坏", normalize("好，，坏"))
        assertEquals("等等…", normalize("等等……"))
        assertEquals("真的？！", normalize("真的？！"))
    }

    @Test
    fun zeroWidthCharsAreRemoved() {
        assertEquals("你好世界", normalize("你好\u200B世界\uFEFF"))
    }
```

- [ ] **Step 2: 运行测试确认失败**

Run: `.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.PiperTextNormalizerTest"`
Expected: FAIL（`repeatedPunctuationIsCollapsed` 与 `zeroWidthCharsAreRemoved` 断言不符）。

- [ ] **Step 3: 实现**

在 `PiperTextNormalizer.kt` 的 `VERSION` 正则之后（第 140 行附近，`fun normalize` 之前）加入：

```kotlin
    private val REPEATED_PUNCTUATION = Regex("""([。！？!?，,、；;：:…])\1+""")
    private val ZERO_WIDTH = Regex("""[\u200B-\u200F\uFEFF\u2060]""")
```

在 `fun normalize` 末尾、`return s` 之前（当前第 213 行 `return s` 处）改为：

```kotlin
        s = REPEATED_PUNCTUATION.replace(s, "$1")
        s = ZERO_WIDTH.replace(s, "")

        return s
```

> 说明：`\1` 是反向引用，只折叠**同一种**标点的连续重复，`？！` 这种混排不会被合并；`—` 故意排除，避免把中文破折号 `——` 折成一个。

- [ ] **Step 4: 运行测试确认通过**

Run: `.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.PiperTextNormalizerTest"`
Expected: PASS（全部用例）。

- [ ] **Step 5: 提交**

```bash
git add app/src/main/java/io/legado/app/help/readaloud/playback/PiperTextNormalizer.kt app/src/test/java/io/legado/app/help/readaloud/playback/PiperTextNormalizerTest.kt
git commit -m "feat(piper): 规范化重复标点与零宽字符"
```

---

## Task 2: A/B — 新增纯函数韵律层 `PiperProsodyRenderer`

**Files:**
- Create: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperProsodyRenderer.kt`
- Test: `app/src/test/java/io/legado/app/help/readaloud/playback/PiperProsodyRendererTest.kt`

- [ ] **Step 1: 写失败测试**

新建 `app/src/test/java/io/legado/app/help/readaloud/playback/PiperProsodyRendererTest.kt`：

```kotlin
package io.legado.app.help.readaloud.playback

import io.legado.app.domain.model.readaloud.SpeechRoleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PiperProsodyRendererTest {

    @Test
    fun `splits on strong punctuation and keeps it`() {
        assertEquals(
            listOf("你好。", "再见！"),
            PiperProsodyRenderer.splitClauses("你好。再见！"),
        )
    }

    @Test
    fun `blank text yields no clauses`() {
        assertTrue(PiperProsodyRenderer.splitClauses("   ").isEmpty())
    }

    @Test
    fun `silence length depends on ending punctuation`() {
        assertEquals(300, PiperProsodyRenderer.silenceMsFor("你好。"))
        assertEquals(450, PiperProsodyRenderer.silenceMsFor("等等…"))
        assertEquals(250, PiperProsodyRenderer.silenceMsFor("好吧；"))
        assertEquals(120, PiperProsodyRenderer.silenceMsFor("嗯，"))
    }

    @Test
    fun `render concatenates clauses with inter-clause silence`() {
        val out = PiperProsodyRenderer.render(
            text = "一二。三四。",
            roleType = SpeechRoleType.Narrator,
            emotion = "",
            baseSpeed = 1f,
            sampleRate = 1000,
            trailingSilenceMs = 0,
            synthesize = { _, _ -> FloatArray(100) },
        )
        // 2 个子句 × 100 + 1 段句间静音（300ms @1000Hz = 300）
        assertEquals(500, out.size)
    }

    @Test
    fun `render appends trailing silence`() {
        val out = PiperProsodyRenderer.render(
            text = "你好。",
            roleType = SpeechRoleType.Narrator,
            emotion = "",
            baseSpeed = 1f,
            sampleRate = 1000,
            trailingSilenceMs = 300,
            synthesize = { _, _ -> FloatArray(100) },
        )
        assertEquals(400, out.size)
    }

    @Test
    fun `empty synthesis yields empty output`() {
        val out = PiperProsodyRenderer.render(
            text = "你好。",
            roleType = SpeechRoleType.Narrator,
            emotion = "",
            baseSpeed = 1f,
            sampleRate = 1000,
            trailingSilenceMs = 0,
            synthesize = { _, _ -> FloatArray(0) },
        )
        assertTrue(out.isEmpty())
    }

    @Test
    fun `speed varies by role and emotion`() {
        val base = PiperProsodyRenderer.speedFor("好。", SpeechRoleType.Narrator, "neutral", 1f)
        val character =
            PiperProsodyRenderer.speedFor("好。", SpeechRoleType.Character, "neutral", 1f)
        assertTrue(character > base)

        val sad = PiperProsodyRenderer.speedFor("好。", SpeechRoleType.Narrator, "sad", 1f)
        assertTrue(sad < base)
    }

}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.PiperProsodyRendererTest"`
Expected: FAIL（`PiperProsodyRenderer` 未定义 / 编译失败）。

- [ ] **Step 3: 实现 `PiperProsodyRenderer.kt`**

新建 `app/src/main/java/io/legado/app/help/readaloud/playback/PiperProsodyRenderer.kt`：

```kotlin
package io.legado.app.help.readaloud.playback

import io.legado.app.domain.model.readaloud.SpeechEmotion
import io.legado.app.domain.model.readaloud.SpeechRoleType
import kotlin.math.roundToInt

/**
 * Piper（VITS/Matcha）离线朗读的纯软件韵律层。
 *
 * 在声学模型之外决定「怎么读」：按强标点切子句、按角色/情绪微调逐句语速、
 * 在子句之间与句末插入静音，最后拼成一段 PCM。
 *
 * 全部为确定性纯函数，不依赖 Android，便于 JVM 单测。
 */
object PiperProsodyRenderer {

    /** 韵律算法版本；变更会改变缓存文件名，用于安全失效旧缓存。 */
    const val VERSION = "piper-prosody-v1"

    private val STRONG_BREAKS = charArrayOf('。', '！', '？', '!', '?', '…', '；', ';', '—')
    private val SECONDARY_BREAKS = charArrayOf('，', ',', '、', '：', ':')
    private val CLOSING_QUOTES = charArrayOf('”', '’', '"', '』', '」', '）', ')')
    private const val MAX_CLAUSE_CHARS = 120

    /** 按强标点把文本切成子句，标点保留在子句末尾。 */
    fun splitClauses(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val clauses = ArrayList<String>()
        val buffer = StringBuilder()
        for (ch in text) {
            buffer.append(ch)
            if (ch in STRONG_BREAKS) {
                if (buffer.isNotEmpty()) {
                    clauses.add(buffer.toString())
                    buffer.setLength(0)
                }
            }
        }
        if (buffer.isNotEmpty()) clauses.add(buffer.toString())
        return clauses.flatMap { boundLength(it) }.filter { it.isNotBlank() }
    }

    /** 超长子句按次级标点（退化时硬切）切成不超过 [MAX_CLAUSE_CHARS] 的块。 */
    private fun boundLength(clause: String): List<String> {
        if (clause.length <= MAX_CLAUSE_CHARS) return listOf(clause)
        val result = ArrayList<String>()
        var start = 0
        while (start < clause.length) {
            var end = (start + MAX_CLAUSE_CHARS).coerceAtMost(clause.length)
            if (end < clause.length) {
                for (i in end - 1 downTo start + 1) {
                    if (clause[i] in SECONDARY_BREAKS) {
                        end = i + 1
                        break
                    }
                }
            }
            result.add(clause.substring(start, end))
            start = end
        }
        return result
    }

    /** 子句间静音长度（毫秒），按子句末尾标点决定。 */
    fun silenceMsFor(endingClause: String): Int {
        val c = lastSpokenChar(endingClause) ?: return 120
        return when (c) {
            '。', '！', '？', '!', '?' -> 300
            '…', '—' -> 450
            '；', ';' -> 250
            '，', ',', '、', '：', ':' -> 120
            else -> 120
        }
    }

    /** 整段 cue 结尾的静音长度（毫秒），按标点与角色决定。 */
    fun trailingSilenceMsFor(text: String, roleType: SpeechRoleType): Int {
        val base = when (val c = lastSpokenChar(text)) {
            '。', '！', '？', '!', '?' -> 300
            '…', '—' -> 400
            '；', ';' -> 240
            '，', ',', '、', '：', ':' -> 140
            null -> 120
            else -> 120
        }
        return when (roleType) {
            SpeechRoleType.Narrator -> base
            SpeechRoleType.Character -> (base - 40).coerceAtLeast(100)
            SpeechRoleType.Thought -> (base - 20).coerceAtLeast(120)
            else -> base
        }
    }

    /** 逐句语速：在 base 上按角色、情绪、句长做小幅确定性调制。 */
    fun speedFor(
        clause: String,
        roleType: SpeechRoleType,
        emotion: String,
        baseSpeed: Float,
    ): Float {
        var speed = baseSpeed
        speed += when (roleType) {
            SpeechRoleType.Character -> 0.05f
            SpeechRoleType.Thought -> -0.05f
            else -> 0f
        }
        speed += when (SpeechEmotion.fromStorage(emotion)) {
            SpeechEmotion.Cheerful,
            SpeechEmotion.Angry,
            SpeechEmotion.Surprised,
            SpeechEmotion.Fearful -> 0.05f
            SpeechEmotion.Sad,
            SpeechEmotion.Calm,
            SpeechEmotion.Whispering -> -0.06f
            SpeechEmotion.Disgusted -> 0.02f
            SpeechEmotion.Neutral -> 0f
        }
        if (clause.length > 40) speed -= 0.03f
        return speed.coerceIn(0.5f, 2.0f)
    }

    /**
     * 合成整段文本：逐子句调用 [synthesize] 取 PCM，按标点插入子句间静音，
     * 末尾按需追加 [trailingSilenceMs]，拼接为一个 FloatArray。
     */
    fun render(
        text: String,
        roleType: SpeechRoleType,
        emotion: String,
        baseSpeed: Float,
        sampleRate: Int,
        trailingSilenceMs: Int,
        synthesize: (String, Float) -> FloatArray,
    ): FloatArray {
        val clauses = splitClauses(text)
        if (clauses.isEmpty()) return FloatArray(0)
        val pieces = ArrayList<FloatArray>()
        var total = 0
        clauses.forEachIndexed { index, clause ->
            val samples = synthesize(clause, speedFor(clause, roleType, emotion, baseSpeed))
            if (samples.isNotEmpty()) {
                pieces.add(samples)
                total += samples.size
            }
            if (index < clauses.lastIndex) {
                val silence = msToSamples(silenceMsFor(clause), sampleRate)
                if (silence > 0) {
                    pieces.add(FloatArray(silence))
                    total += silence
                }
            }
        }
        if (trailingSilenceMs > 0) {
            val silence = msToSamples(trailingSilenceMs, sampleRate)
            if (silence > 0) {
                pieces.add(FloatArray(silence))
                total += silence
            }
        }
        if (total == 0) return FloatArray(0)
        val output = FloatArray(total)
        var offset = 0
        for (piece in pieces) {
            piece.copyInto(output, offset)
            offset += piece.size
        }
        return output
    }

    private fun lastSpokenChar(text: String): Char? {
        var i = text.length - 1
        while (i >= 0) {
            val c = text[i]
            if (c.isWhitespace() || c in CLOSING_QUOTES) {
                i--
                continue
            }
            return c
        }
        return null
    }

    private fun msToSamples(ms: Int, sampleRate: Int): Int =
        if (ms <= 0) 0 else (sampleRate * (ms / 1000.0)).roundToInt()
}
```

- [ ] **Step 4: 运行测试确认通过**

Run: `.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.PiperProsodyRendererTest"`
Expected: PASS。

- [ ] **Step 5: 提交**

```bash
git add app/src/main/java/io/legado/app/help/readaloud/playback/PiperProsodyRenderer.kt app/src/test/java/io/legado/app/help/readaloud/playback/PiperProsodyRendererTest.kt
git commit -m "feat(piper): 新增韵律层（切句/定速/停顿/拼接）"
```

---

## Task 3: A/B — 把韵律层接入 Piper 合成

**Files:**
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperTtsFileSynthesizer.kt`
- Modify: `app/src/main/java/io/legado/app/service/HttpReadAloudService.kt`
- Test: `app/src/test/java/io/legado/app/help/readaloud/playback/PiperTextNormalizerTest.kt`（已存在，仅回归）

- [ ] **Step 1: 修改 `PiperTtsFileSynthesizer.synthesize` 签名与实现**

将 `PiperTtsFileSynthesizer.kt` 的 `synthesize`（第 25-49 行）整体替换为：

```kotlin
    /** 合成一段文本为 WAV 文件（含韵律：切句/逐句语速/停顿）。 */
    suspend fun synthesize(
        text: String,
        output: File,
        baseSpeed: Float = 1f,
        roleType: SpeechRoleType = SpeechRoleType.Unknown,
        emotion: String = "",
        trailingSilenceMs: Int = 0,
        modelKey: String = PiperModelManager.MODELS.first().key,
    ): Boolean = semaphore.withPermit {
        withContext(Dispatchers.IO) {
            PiperEnginePool.withEngine(appContext, modelKey) { engine ->
                runCatching {
                    val sampleRate = engine.sampleRate()
                    val samples = PiperProsodyRenderer.render(
                        text = text,
                        roleType = roleType,
                        emotion = emotion,
                        baseSpeed = baseSpeed,
                        sampleRate = sampleRate,
                        trailingSilenceMs = trailingSilenceMs,
                        synthesize = { clause, speed -> engine.synthesize(clause, speed) },
                    )
                    if (samples.isEmpty()) {
                        AppLog.put("PiperTtsFileSynthesizer: 空采样 text='${text.take(50)}'")
                        return@runCatching false
                    }
                    output.parentFile?.mkdirs()
                    val wav = WavCodec.pcm16ToWav(WavCodec.floatToPcm16(samples), sampleRate)
                    output.writeBytes(wav)
                    output.length() > 0L
                }.getOrElse {
                    AppLog.put("PiperTtsFileSynthesizer: 合成异常 ${it.localizedMessage}", it)
                    false
                }
            } ?: false
        }
    }
```

在文件顶部 import 区加入（若不存在）：

```kotlin
import io.legado.app.domain.model.readaloud.SpeechRoleType
```

- [ ] **Step 2: 更新 `HttpReadAloudService` 的 Piper 调用点**

在 `HttpReadAloudService.kt` 的 `synthesizeSingleCue` 中，把 `ReadAloudVoice.ENGINE_PIPER -> { ... }` 分支（当前第 684-701 行）整体替换为：

```kotlin
                ReadAloudVoice.ENGINE_PIPER -> {
                    val output = getSpeakFileAsMd5(fileName)
                    // 缓存命中：文件名 md5 已含 sourceKey(模型/voice/revision)，
                    // 同文本同模型直接复用，避免 CPU 推理重复劳动。
                    if (output.isFile && output.length() > WAV_HEADER_SIZE) {
                        AppLog.putDebug("Piper 缓存命中: $fileName")
                        true
                    } else {
                        val globalRate = if (readAloudSettings.ttsFollowSys) 1f
                        else (readAloudSettings.ttsSpeechRate + 5) / 10f
                        val modelKey = routedVoice.engineId
                            .takeIf { PiperModelManager.isSupported(it) }
                            ?: PiperModelManager.MODELS.first().key
                        val cueRoleType = cue?.roleType ?: SpeechRoleType.Unknown
                        val trailingSilenceMs = if (readAloudSettings.ttsParagraphInterval > 0) {
                            0
                        } else {
                            PiperProsodyRenderer.trailingSilenceMsFor(speakText, cueRoleType)
                        }
                        piperTtsFileSynthesizer.synthesize(
                            text = speakText,
                            output = output,
                            baseSpeed = globalRate,
                            roleType = cueRoleType,
                            emotion = cue?.emotion.orEmpty(),
                            trailingSilenceMs = trailingSilenceMs,
                            modelKey = modelKey,
                        )
                    }
                }
```

在 `HttpReadAloudService.kt` 的 import 区加入（若不存在）：

```kotlin
import io.legado.app.help.readaloud.playback.PiperProsodyRenderer
```

- [ ] **Step 3: 编译**

Run: `.\gradlew.bat :app:compileAppDebugKotlin`
Expected: BUILD SUCCESSFUL。

- [ ] **Step 4: 单元测试回归**

Run: `.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.*"`
Expected: PASS。

- [ ] **Step 5: 提交**

```bash
git add app/src/main/java/io/legado/app/help/readaloud/playback/PiperTtsFileSynthesizer.kt app/src/main/java/io/legado/app/service/HttpReadAloudService.kt
git commit -m "feat(piper): 合成接入韵律层（停顿/逐句语速）"
```

> 此任务结束后：Piper 已具备停顿与逐句语速；语速仍由合成端 `globalRate` 承担（行为不回退）。Task 4 再做语速下沉。

---

## Task 4: F — 语速下沉到播放器 + 缓存名解耦 + 缓存键纳入韵律

**Files:**
- Modify: `app/src/main/java/io/legado/app/service/HttpReadAloudService.kt`

- [ ] **Step 1: Piper 缓存 sourceKey 纳入韵律版本/角色/情绪**

将 `sourceKeyForCue` 中的 `ReadAloudVoice.ENGINE_PIPER ->` 分支（当前第 1129-1130 行）：

```kotlin
            ReadAloudVoice.ENGINE_PIPER ->
                "piper:${routedVoice.id}:${routedVoice.revision}:${routedVoice.speakerId}"
```

替换为：

```kotlin
            ReadAloudVoice.ENGINE_PIPER ->
                "piper:${routedVoice.id}:${routedVoice.revision}:${routedVoice.speakerId}:" +
                        "${PiperProsodyRenderer.VERSION}:${cueRoleType.storageValue}:$cueEmotion"
```

- [ ] **Step 2: 文件名支持与用户语速解耦**

将 `md5SpeakFileName`（当前第 1083-1092 行）替换为：

```kotlin
    private fun md5SpeakFileName(
        content: String,
        textChapter: TextChapter? = this.textChapter,
        httpTts: HttpTTS? = ReadAloud.httpTTS,
        sourceKey: String = httpTts?.url.orEmpty(),
        rateToken: String = speechRate.toString(),
    ): String {
        val titleToUse = textChapter?.chapter?.title ?: ""
        return MD5Utils.md5Encode16(titleToUse) + "_" +
                MD5Utils.md5Encode16("$sourceKey-|-$rateToken-|-$content")
    }
```

在 `sourceKeyForCue` 方法之前加入：

```kotlin
    /** Piper 的缓存名不含用户语速（语速由播放器承担）；其他引擎保持旧行为。 */
    private fun rateTokenFor(voice: ReadAloudVoice): String =
        if (voice.engineType == ReadAloudVoice.ENGINE_PIPER) {
            PiperProsodyRenderer.VERSION
        } else {
            speechRate.toString()
        }
```

- [ ] **Step 3: 所有 Piper 相关 `md5SpeakFileName` 调用补 `rateToken`**

按行号逐处修改（其余 HTTP/云分支保持默认，不改）：

1. `prepareFirstCueStreamingCandidate`（第 320 行）：
```kotlin
        val fileName = md5SpeakFileName(text, sourceKey = sourceKey, rateToken = rateTokenFor(voice))
```
2. `synthesizeAndEnqueueRemaining` 空文本兜底（第 406、413 行）——两处都改为：
```kotlin
                    createSilentSound(md5SpeakFileName(text, sourceKey = sourceKey, rateToken = rateTokenFor(routedVoice)))
```
3. 同方法取文件名（第 417 行）：
```kotlin
                val fileName = md5SpeakFileName(text, sourceKey = sourceKey, rateToken = rateTokenFor(routedVoice))
```
4. 同方法 fallback 块（第 426-433 行）整体替换为：
```kotlin
            val fallbackVoice = voiceForCue(playbackQueue, index, httpTts)
            val file = filesReady[index] ?: getSpeakFileAsMd5(
                md5SpeakFileName(
                    cuePlaybackText(index),
                    sourceKey = sourceKeyForCue(fallbackVoice, cue = null, httpTts = httpTts),
                    rateToken = rateTokenFor(fallbackVoice),
                )
            )
```
5. `synthesizeChapterCues`（第 582-584 行）：
```kotlin
                    val fileName = md5SpeakFileName(
                        content, prepared.textChapter, sourceKey = sourceKey,
                        rateToken = rateTokenFor(routedVoice),
                    )
```
6. `synthesizeSingleCue`（第 631 行）：
```kotlin
        val fileName = md5SpeakFileName(content, textChapter, sourceKey = sourceKey, rateToken = rateTokenFor(routedVoice))
```

> 注意：第 829、929、943 行属于 HTTP/云流式分支，**不要**加 `rateToken`。

- [ ] **Step 4: 合成恒定 1×（用户语速改由播放器承担）**

在 `synthesizeSingleCue` 的 Piper 分支中，删除 `globalRate` 计算并把 `baseSpeed = globalRate` 改为 `baseSpeed = 1f`：

```kotlin
                    } else {
                        val modelKey = routedVoice.engineId
                            .takeIf { PiperModelManager.isSupported(it) }
                            ?: PiperModelManager.MODELS.first().key
                        val cueRoleType = cue?.roleType ?: SpeechRoleType.Unknown
                        val trailingSilenceMs = if (readAloudSettings.ttsParagraphInterval > 0) {
                            0
                        } else {
                            PiperProsodyRenderer.trailingSilenceMsFor(speakText, cueRoleType)
                        }
                        piperTtsFileSynthesizer.synthesize(
                            text = speakText,
                            output = output,
                            baseSpeed = 1f,
                            roleType = cueRoleType,
                            emotion = cue?.emotion.orEmpty(),
                            trailingSilenceMs = trailingSilenceMs,
                            modelKey = modelKey,
                        )
                    }
```

在 `streamFirstCue`（当前第 331-332 行）把：
```kotlin
        val speed = if (readAloudSettings.ttsFollowSys) 1f
        else (readAloudSettings.ttsSpeechRate + 5) / 10f
```
替换为：
```kotlin
        // 首句流式保持 1×，用户语速由播放器承担（与缓存命名一致）。
        val speed = 1f
```

- [ ] **Step 5: 新增播放器语速应用**

在 `HttpReadAloudService` 中，`speechRate` 字段定义之后（第 155 行 `private var speechRate...` 之后）加入：

```kotlin
    private fun isPiperPlayback(): Boolean {
        val cue = playbackQueue.cues.getOrNull(nowSpeak) ?: return false
        val voice = cue.voice ?: cue.fallbackVoices.firstOrNull() ?: return false
        return voice.engineType == ReadAloudVoice.ENGINE_PIPER
    }

    /** Piper 用播放器语速（保音高）；非 Piper 会话强制 1×。 */
    private fun applyPiperPlaybackSpeed() {
        val rate = ((if (readAloudSettings.ttsFollowSys) 5 else readAloudSettings.ttsSpeechRate) + 5) / 10f
        val speed = if (isPiperPlayback()) rate.coerceIn(0.5f, 2.0f) else 1f
        exoPlayer.setPlaybackSpeed(speed)
    }
```

- [ ] **Step 6: 在四处调用 `applyPiperPlaybackSpeed()`**

1. `play()` 中 `super.play()` 之后：
```kotlin
        } else {
            super.play()
            applyPiperPlaybackSpeed()
            if (readAloudSettings.streamReadAloudAudio && !hasFileSynthesisCue()) {
```

2. `onPlaybackStateChanged` 的 `Player.STATE_READY ->` 分支，`if (pause) return` 之后、`exoPlayer.play()` 之前：
```kotlin
            Player.STATE_READY -> {
                if (pause) return
                applyPiperPlaybackSpeed()
                exoPlayer.play()
                upPlayPos()
            }
```

3. `onCreate` 设置收集器：
```kotlin
        lifecycleScope.launch {
            readAloudSettingsGateway.settings.collectLatest {
                readAloudSettings = it
                applyPiperPlaybackSpeed()
            }
        }
```
（将原来的 `collectLatest { readAloudSettings = it }` 替换为上面三段体。）

4. `upSpeechRate` 开头：
```kotlin
    override fun upSpeechRate(reset: Boolean) {
        if (isPiperPlayback()) {
            applyPiperPlaybackSpeed()
            return
        }
        downloadTask?.cancel()
        preDownloadJob?.cancel()
        exoPlayer.stop()
        speechRate = speechRatePlay + 5
        if (readAloudSettings.streamReadAloudAudio) {
            downloadAndPlayAudiosStream()
        } else {
            downloadAndPlayAudios()
        }
    }
```

- [ ] **Step 7: 编译**

Run: `.\gradlew.bat :app:compileAppDebugKotlin`
Expected: BUILD SUCCESSFUL。

- [ ] **Step 8: 单元测试**

Run: `.\gradlew.bat test`
Expected: PASS。

- [ ] **Step 9: 提交**

```bash
git add app/src/main/java/io/legado/app/service/HttpReadAloudService.kt
git commit -m "feat(piper): 语速下沉播放器并按韵律版本解耦缓存"
```

---

## Task 5: D — 同角色片段合并回归测试（无生产改动）

**Files:**
- Test: `app/src/test/java/io/legado/app/help/readaloud/segment/RuleBasedSpeechSegmenterTest.kt`

- [ ] **Step 1: 写回归测试**

在 `RuleBasedSpeechSegmenterTest.kt` 的 `does not treat apostrophe inside word as quote` 用例之后加入：

```kotlin
    @Test
    fun `merges adjacent same role quotes`() {
        val paragraph = paragraph(0, "“好。”“嗯。”")

        val result = RuleBasedSpeechSegmenter.segment(listOf(paragraph))

        assertEquals(1, result.size)
        assertEquals("“好。”“嗯。”", result.single().text)
        assertEquals(SpeechRoleType.Character, result.single().roleType)
        assertCoverage(listOf(paragraph), result)
    }
```

- [ ] **Step 2: 运行确认通过（验证既有 `mergeAdjacent` 已覆盖 D）**

Run: `.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.segment.RuleBasedSpeechSegmenterTest"`
Expected: PASS。若失败，说明 `mergeAdjacent` 行为已变——此时应停止并报告，不要改生产代码。

- [ ] **Step 3: 提交**

```bash
git add app/src/test/java/io/legado/app/help/readaloud/segment/RuleBasedSpeechSegmenterTest.kt
git commit -m "test(readaloud): 锁定同角色相邻片段合并行为"
```

---

## Task 6: 全量验证

- [ ] **Step 1: 编译 + 全量单测**

Run: `.\gradlew.bat :app:compileAppDebugKotlin`
Run: `.\gradlew.bat test`
Expected: 均 BUILD SUCCESSFUL。

- [ ] **Step 2: Lint（快速）**

Run: `.\gradlew.bat lint`
Expected: 无新增 error（既有 warning 可忽略）。

- [ ] **Step 3: 真机手测清单（Piper 引擎）**

逐项确认：
1. 朗读中文段落，句号/逗号处有自然停顿，不再「一口气念完」。
2. 对话（引号）与旁白语速略有差异，整体平滑不突兀。
3. 朗读中拖动语速滑杆：**不重新合成**、立即变速（确认 `upSpeechRate` 走 Piper 分支）。
4. 同一段文本二次播放命中缓存（日志 `Piper 缓存命中`）。
5. 首句仍能较快出声（流式为 1×，播放器变速生效）。
6. 切到云 TTS/系统 TTS 后，语速仍正常（非 Piper 强制 1× 播放、由各自引擎承担）。

---

## Self-Review 结果

- **Spec 覆盖**：A（停顿）→ Task 2/3；B（逐句语速）→ Task 2/3；D（合并）→ Task 5；E（规范化）→ Task 1；F（语速下沉+缓存解耦）→ Task 4。全覆盖。
- **类型一致性**：`PiperProsodyRenderer.render(...)` 入参在 Task 2 定义、Task 3 调用一致；`synthesize(text, output, baseSpeed, roleType, emotion, trailingSilenceMs, modelKey)` 在 Task 3 定义、调用一致；Task 4 仅把 `baseSpeed` 由 `globalRate` 改 `1f`。
- **无占位符**：所有步骤含完整代码与命令，无 TBD/TODO。
- **不可回退点**：Task 3 结束语速仍走合成端，不回退；Task 4 才切换为播放器语速并同步缓存名。
