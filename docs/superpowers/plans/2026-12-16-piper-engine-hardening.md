# Piper 引擎加固与优化 实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 修掉 Piper 本地朗读链路上的 2 个正确性缺陷（provider 崩溃标记跨模型串味且可能永久不可用、chaowen 丢 espeak 导致英文/OOV 静音）与 3 个一致性问题（流式绕过韵律层、缓存非原子写、引擎互斥没落在引擎上），并做 5 项性能/可观测优化。

**Architecture:** 把"选哪个推理后端"抽成纯函数策略（可 JVM 单测），provider 崩溃标记改成按模型隔离；VITS 同时传 lexicon 与 espeak dataDir；流式合成复用 `PiperProsodyRenderer` 的切句/停顿逻辑；WAV 落盘改「临时文件 + rename」；引擎级 `Mutex` 下沉到 `PiperEnginePool`。

**Tech Stack:** Kotlin 2.x / Jetpack Compose / sherpa-onnx 1.13.8 (OfflineTts) / kotlinx-coroutines / JUnit4（`app/src/test`，纯 JVM）。

**约定（实现者必读）**

- 所有命令在仓库根目录 `D:\Users\xyz24\AndroidStudioProjects\legado-with-MD3\legado-with-MD3-main` 执行。
- 所有 app 任务带 `App` flavor 前缀（`:app:compileAppDebugKotlin`，不是 `compileDebugKotlin`）。
- 若 `JAVA_HOME` 不是 21：先执行 `$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'`。
- 不要用 `--offline`。
- 每个 Task 结束都要有一次 commit；commit message 已给出，照抄。
- 包的根路径是 `io.legado.app`，源码在 `app/src/main/java/io/legado/app/`。

---

## 文件结构（本次改动全景）

| 动作 | 文件 | 职责 |
|---|---|---|
| 新建 | `app/src/main/java/io/legado/app/help/readaloud/playback/PiperProviderPolicy.kt` | 纯函数：provider 候选排序/过滤 |
| 新建 | `app/src/test/java/io/legado/app/help/readaloud/playback/PiperProviderPolicyTest.kt` | 上一项的 JVM 单测 |
| 新建 | `app/src/test/java/io/legado/app/help/readaloud/playback/PiperModelManagerTest.kt` | 线程数策略单测 |
| 修改 | `.../playback/PiperEngine.kt` | provider 标记按模型隔离 + 兜底失败路径 + VITS 同时传 lexicon/dataDir |
| 修改 | `.../playback/PiperEnginePool.kt` | 每引擎互斥、失败冷却、低内存上限、内存紧张回收 |
| 修改 | `.../playback/PiperTtsFileSynthesizer.kt` | 流式走韵律层、原子落盘、取消语义 |
| 修改 | `.../playback/WavCodec.kt` | 原子写 + 就地回填 WAV 头 |
| 修改 | `.../playback/PiperProsodyRenderer.kt` | 子句上限 120→60、暴露 `silenceSamples` |
| 修改 | `.../playback/PiperModelManager.kt` | 线程数按 CPU 核数收敛 |
| 修改 | `.../service/HttpReadAloudService.kt` | 把 role/emotion/句末停顿传给流式合成 |
| 修改 | `.../ui/book/readaloud/player/ReadAloudPlayerScreen.kt` | 后端状态刷新、预热当前模型 |
| 修改 | `app/src/androidTest/.../PiperStreamingSynthesizerTest.kt` | 跟随新签名 |
| 修改 | `app/src/test/.../WavCodecTest.kt`、`.../PiperProsodyRendererTest.kt` | 新增断言 |
| 修改 | `CHANGELOG.md`、`skills/tts-native-crash-diagnosis/SKILL.md` | 事实同步 |

---

### Task 1: 抽出 provider 候选策略（纯函数 + 单测）

**Files:**
- Create: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperProviderPolicy.kt`
- Create: `app/src/test/java/io/legado/app/help/readaloud/playback/PiperProviderPolicyTest.kt`

- [ ] **Step 1: 先写失败测试**

创建 `app/src/test/java/io/legado/app/help/readaloud/playback/PiperProviderPolicyTest.kt`：

```kotlin
package io.legado.app.help.readaloud.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PiperProviderPolicyTest {

    @Test
    fun `nnapi first when enabled on a real device`() {
        assertEquals(
            listOf("nnapi", "xnnpack", "cpu"),
            PiperProviderPolicy.candidates(nnapiEnabled = true, isEmulator = false, bad = emptySet()),
        )
    }

    @Test
    fun `nnapi skipped when disabled`() {
        assertEquals(
            listOf("xnnpack", "cpu"),
            PiperProviderPolicy.candidates(nnapiEnabled = false, isEmulator = false, bad = emptySet()),
        )
    }

    @Test
    fun `nnapi skipped on emulator even when enabled`() {
        assertEquals(
            listOf("xnnpack", "cpu"),
            PiperProviderPolicy.candidates(nnapiEnabled = true, isEmulator = true, bad = emptySet()),
        )
    }

    @Test
    fun `bad providers are skipped`() {
        assertEquals(
            listOf("cpu"),
            PiperProviderPolicy.candidates(
                nnapiEnabled = true,
                isEmulator = false,
                bad = setOf("nnapi", "xnnpack"),
            ),
        )
    }

    @Test
    fun `all providers bad yields empty so caller must fail fast`() {
        val result = PiperProviderPolicy.candidates(
            nnapiEnabled = true,
            isEmulator = false,
            bad = setOf("nnapi", "xnnpack", "cpu"),
        )
        assertTrue("空列表表示不能再尝试原生初始化", result.isEmpty())
    }
}
```

- [ ] **Step 2: 跑测试确认失败（类不存在）**

Run: `.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.PiperProviderPolicyTest"`
Expected: 编译失败，`Unresolved reference: PiperProviderPolicy`。

- [ ] **Step 3: 实现策略**

创建 `app/src/main/java/io/legado/app/help/readaloud/playback/PiperProviderPolicy.kt`：

```kotlin
package io.legado.app.help.readaloud.playback

/**
 * 推理后端（ORT provider）候选策略。
 *
 * 纯函数，便于 JVM 单测：给定 GPU 开关、是否模拟器与已知"坏"后端，返回按优先级排序的候选。
 *
 * 返回空列表表示**所有兜底都被崩溃自愈禁用**——调用方必须直接抛 Java 异常，
 * 绝不能"再试一次"：原生崩溃 (SIGABRT) 不可捕获，重试只会变成每次启动都崩。
 */
internal object PiperProviderPolicy {

    /** 优先级从高到低。 */
    val ALL = listOf("nnapi", "xnnpack", "cpu")

    fun candidates(
        nnapiEnabled: Boolean,
        isEmulator: Boolean,
        bad: Set<String>,
    ): List<String> = ALL.filter { provider ->
        provider !in bad && !(provider == "nnapi" && (!nnapiEnabled || isEmulator))
    }
}
```

- [ ] **Step 4: 跑测试确认通过**

Run: `.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.PiperProviderPolicyTest"`
Expected: `BUILD SUCCESSFUL`，5 个测试通过。

- [ ] **Step 5: 提交**

```bash
git add app/src/main/java/io/legado/app/help/readaloud/playback/PiperProviderPolicy.kt app/src/test/java/io/legado/app/help/readaloud/playback/PiperProviderPolicyTest.kt
git commit -m "refactor(piper): 抽出 provider 候选策略并加单测"
```

---

### Task 2: provider 崩溃标记按模型隔离 + 全禁用时快速失败

**Files:**
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperEngine.kt`（约 106–167 行整段替换；文件末尾 `setNnapiEnabled`）

**背景（照做即可，不要改设计）：**

- 崩溃标记 key 从 `bad_<provider>` 改成 `bad_<modelKey>_<provider>`，避免"chaowen 在 NNAPI 崩了导致 baker 也不能用 NNAPI"。
- `last_attempt` 同理改成 `last_attempt_<modelKey>`。
- 旧版本的全局 key 启动时清掉一次（迁移）。
- 候选列表为空 ⇒ 抛 Java 异常（不碰原生），并在提示里告诉用户开关在哪。
- GPU 开关同时充当"重新探测"入口：切换时清空**所有**模型的崩溃标记。

- [ ] **Step 1: 替换 provider 选择与初始化整段代码**

在 `PiperEngine.kt` 中，从注释行 `// provider 选择：优先 NNAPI（GPU/DSP/NPU），其次 XNNPACK（CPU 优化、稳定快速），最后 CPU。` 开始，到 `AppLog.put("PiperEngine init ok provider=$providerUsed sampleRate=${tts.sampleRate()}")` 这一行为止，**整段删除并替换为**：

```kotlin
        // provider 选择：优先 NNAPI（GPU/DSP/NPU），其次 XNNPACK（CPU 优化），最后 CPU。
        // NNAPI 在部分设备上初始化会原生崩溃（Java try/catch 拦不住），这里用 SharedPreferences 做崩溃自愈：
        // 尝试前写 last_attempt_<model>，成功后清除；下次发现标记仍在 ⇒ 上次是原生崩溃 ⇒ 禁用该 provider。
        // 标记按【模型】隔离：chaowen 在 NNAPI 崩过，不应牵连 baker 继续用 NNAPI。
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // 旧版本用的是全局 key（bad_<provider> / last_attempt），会跨模型串味，迁移时直接清掉。
        runCatching {
            val legacy = prefs.all.keys.filter {
                it == "last_attempt" ||
                    it == "bad_nnapi" || it == "bad_xnnpack" || it == "bad_cpu"
            }
            if (legacy.isNotEmpty()) {
                val editor = prefs.edit()
                legacy.forEach { editor.remove(it) }
                editor.commit()
            }
        }
        val attemptKey = "last_attempt_$modelKey"
        fun badKey(provider: String) = "bad_${modelKey}_$provider"

        val lastAttempt = prefs.getString(attemptKey, null)
        if (lastAttempt != null) {
            prefs.edit().putBoolean(badKey(lastAttempt), true).remove(attemptKey).commit()
            AppLog.put("PiperEngine 检测到 provider=$lastAttempt 上次原生崩溃，已禁用 model=$modelKey")
        }
        val isEmulator = Build.FINGERPRINT.contains("generic", true) ||
            Build.MODEL.contains("Emulator", true) ||
            Build.MODEL.contains("Android SDK", true)
        // NNAPI（GPU）默认关闭：部分设备初始化即原生崩溃。用户可在播放器里显式开启。
        val nnapiEnabled = isNnapiEnabled(appContext)
        if (!nnapiEnabled) {
            AppLog.put("PiperEngine NNAPI(GPU) 未启用，跳过（可在播放器 GPU 加速开关中开启）")
        }
        val badProviders = PiperProviderPolicy.ALL
            .filter { prefs.getBoolean(badKey(it), false) }
            .toSet()
        val candidates = PiperProviderPolicy.candidates(nnapiEnabled, isEmulator, badProviders)

        val failures = mutableListOf<String>()
        var usedProvider = "cpu"
        val ttsInstance = run {
            for (provider in candidates) {
                try {
                    prefs.edit().putString(attemptKey, provider).commit()
                    val config = OfflineTtsConfig(
                        model = modelConfigFactory(provider),
                        ruleFsts = ruleFsts,
                        maxNumSentences = 1,
                    )
                    AppLog.put("PiperEngine init 尝试 provider=$provider model=$modelKey")
                    val tt = OfflineTts(assetManager = assetManager, config = config)
                    prefs.edit().remove(attemptKey).commit()
                    usedProvider = provider
                    return@run tt
                } catch (e: Throwable) {
                    prefs.edit().remove(attemptKey).commit()
                    val detail = "provider=$provider: ${e.message}\n${e.stackTraceToString().take(2000)}"
                    failures.add(detail)
                    AppLog.put("PiperEngine $detail", e)
                }
            }
            null
        }
        val ok = ttsInstance ?: run {
            val detail = if (candidates.isEmpty()) {
                "所有推理后端均被崩溃自愈禁用（${PiperProviderPolicy.ALL.joinToString()}）。" +
                    "在播放器-音色面板把 GPU 加速开关切换一次即可清除标记并重新探测。"
            } else {
                failures.joinToString("\n")
            }
            val diagPath = writeDiag(appContext, preflight, detail)
            val firstLine = failures.firstOrNull()
                ?.lineSequence()
                ?.firstOrNull()
                ?.take(120)
                ?: "所有后端已被禁用"
            val msg = "Piper 初始化失败[$preflight] $firstLine 详情见 $diagPath"
            AppLog.put(msg, toast = true)
            throw IllegalArgumentException(msg)
        }
        tts = ok
        providerUsed = usedProvider
        lastProviderUsed = usedProvider
        AppLog.put("PiperEngine init ok provider=$providerUsed sampleRate=${tts.sampleRate()}")
```

- [ ] **Step 2: 替换 `setNnapiEnabled`**

把 `companion object` 里现有的 `setNnapiEnabled` 整段（含 KDoc）替换为：

```kotlin
        /**
         * 开关 NNAPI(GPU)。
         *
         * 这个开关同时是"重新探测推理后端"的唯一入口：切换（开或关）都会清空所有模型的
         * 崩溃标记与 last_attempt，允许再次尝试；若设备仍会原生崩溃，下次启动会被自愈机制再次禁用。
         * 已加载的引擎不关闭（关闭可能与正在进行的合成冲突），provider 变更在下次加载生效。
         */
        fun setNnapiEnabled(context: Context, enabled: Boolean) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val editor = prefs.edit().putBoolean("nnapi_enabled", enabled)
            prefs.all.keys
                .filter { it.startsWith("bad_") || it.startsWith("last_attempt") }
                .forEach { editor.remove(it) }
            editor.commit()
            PiperEnginePool.invalidate()
        }
```

- [ ] **Step 3: 编译**

Run: `.\gradlew.bat :app:compileAppDebugKotlin`
Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 4: 提交**

```bash
git add app/src/main/java/io/legado/app/help/readaloud/playback/PiperEngine.kt
git commit -m "fix(piper): provider 崩溃标记按模型隔离并在全禁用时快速失败"
```

---

### Task 3: chaowen 同时保留 lexicon 与 espeak（修英文/OOV 静音）

**Files:**
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperEngine.kt`

**背景：** 当前 `hasLexicon` 为真时只传 `lexicon`，`dataDir` 为空 ⇒ 用的是纯 lexicon 前端（`character-lexicon`）。chaowen 的 `lexicon.txt` 有 68058 条中文词、**0 条以 ASCII 字母开头**，所以英文词会 `Skip OOV` 变成静音。sherpa 原生库里有 `Use espeak-ng to handle the OOV`，说明同时给 `lexicon + dataDir` 时英文/生僻字会走 espeak 兜底。

**同时**：`dict/` 目录 chaowen 并不存在，现在硬传 `piper/chaowen/dict` 是坏路径；改为存在才传。

- [ ] **Step 1: 在 `ruleFsts` 定义之后、`val kind = ...` 之前插入目录探测**

定位到：

```kotlin
        val ruleFsts = listOf("date.fst", "phone.fst", "number.fst")
            .mapNotNull { name ->
                assetNames.firstOrNull { it.equals(name, ignoreCase = true) }
            }
            .joinToString(",") { "$assetModelDir/$it" }

        val kind = PiperModelManager.kindOf(modelKey)
```

替换为：

```kotlin
        val ruleFsts = listOf("date.fst", "phone.fst", "number.fst")
            .mapNotNull { name ->
                assetNames.firstOrNull { it.equals(name, ignoreCase = true) }
            }
            .joinToString(",") { "$assetModelDir/$it" }

        // espeak 数据目录 / jieba 词典目录都在 assets 里。AssetManager.list 对不存在的目录返回空数组，
        // 不是 null；只有确认非空才传路径，避免原生层拿到坏路径（历史踩坑：SIGABRT）。
        val hasEspeak = runCatching {
            assetManager.list(espeakPath)?.isNotEmpty() == true
        }.getOrDefault(false)
        val dictPath = "$assetModelDir/dict"
        val hasDict = runCatching {
            assetManager.list(dictPath)?.isNotEmpty() == true
        }.getOrDefault(false)

        val kind = PiperModelManager.kindOf(modelKey)
```

- [ ] **Step 2: 替换 VITS 分支**

把 `PiperModelManager.ModelKind.VITS_ESPEAK -> { ... }` 的整个分支（从 `val onnxPath = ...` 到该分支的 `factory` 结束）替换为：

```kotlin
            PiperModelManager.ModelKind.VITS_ESPEAK -> {
                val onnxPath = "$assetModelDir/$onnxName"
                val hasLexicon = hasPatchedLexicon ||
                    assetNames.any { it.equals("lexicon.txt", ignoreCase = true) }
                AppLog.put(
                    "PiperEngine preflight kind=vits onnx=$onnxPath hasLexicon=$hasLexicon " +
                        "hasEspeak=$hasEspeak hasDict=$hasDict lexicon=$lexiconPath ruleFsts=$ruleFsts"
                )
                // 有 lexicon 时也保留 dataDir：中文词条命中 lexicon，英文/生僻字由 espeak 兜住
                // （sherpa 的 PiperPhonemizeLexicon：Use espeak-ng to handle the OOV）。
                // 只传 lexicon 会让英文变成静音，因为模型 lexicon 里没有任何 ASCII 词条。
                val vits = if (hasLexicon) {
                    OfflineTtsVitsModelConfig(
                        model = onnxPath,
                        lexicon = lexiconPath,
                        tokens = tokensPath,
                        dataDir = if (hasEspeak) espeakPath else "",
                        dictDir = if (hasDict) dictPath else "",
                    )
                } else {
                    OfflineTtsVitsModelConfig(
                        model = onnxPath,
                        tokens = tokensPath,
                        dataDir = if (hasEspeak) espeakPath else "",
                    )
                }
                val factory = { provider: String ->
                    OfflineTtsModelConfig(
                        vits = vits,
                        numThreads = numThreads,
                        debug = false,
                        provider = provider,
                    )
                }
                factory
            }
```

- [ ] **Step 3: 把相邻的旧注释改成事实描述（避免后人再被骗）**

定位：

```kotlin
        // 多音字修正词表以独立 asset 提供（piper_lexicon/<model>.txt），不依赖未入库的模型目录，
        // 因此 CI/正式发布也能带上修正。存在时优先使用；assetManager 模式只接受 asset 相对路径。
```

替换为：

```kotlin
        // 多音字词表以独立 asset 提供（piper_lexicon/<model>.txt），存在时优先使用。
        // 当前内容与模型自带的 lexicon.txt 完全一致（SHA256 相同），留在 APK 的作用是：
        // 以后要改多音字词条时，不必重建 235MB 的模型包也能随 APK 发布。
        // assetManager 模式只接受 asset 相对路径，传绝对路径会原生崩溃。
```

- [ ] **Step 4: 编译**

Run: `.\gradlew.bat :app:compileAppDebugKotlin`
Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 5: 手工验收（有设备才做，记录结果即可）**

安装 debug 包，选「超雯」，朗读：`这个问题很 OK，用 iPhone 拍的 DNA 报告。`
Expected: `OK / iPhone / DNA` 有声音（不再是整词静音）；中文发音不变。

- [ ] **Step 6: 提交**

```bash
git add app/src/main/java/io/legado/app/help/readaloud/playback/PiperEngine.kt
git commit -m "fix(piper): VITS 同时传 lexicon 与 espeak dataDir，修复英文与 OOV 静音"
```

---

### Task 4: WAV 原子落盘 + 就地回填头

**Files:**
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/WavCodec.kt`
- Test: `app/src/test/java/io/legado/app/help/readaloud/playback/WavCodecTest.kt`

**背景：** `writeBytes(output)` 直接写正式缓存；进程被杀会留下"长度 > 44 但内容截断"的文件，而缓存命中判断只看 `length() > 44`，于是永远播半截且不会自愈。

- [ ] **Step 1: 先加失败测试**

在 `WavCodecTest.kt` 的最后一个 `}` 之前追加（并在文件头补 `import java.io.File`、`import java.io.RandomAccessFile`、`import java.nio.file.Files`、`import org.junit.Assert.assertFalse`、`import org.junit.Assert.assertTrue`）：

```kotlin
    @Test
    fun writeWavAtomically_producesPlayableFileAndNoTemp() {
        val dir = Files.createTempDirectory("wavcodec").toFile()
        val target = File(dir, "out.wav")
        val pcm = byteArrayOf(1, 2, 3, 4)
        try {
            assertTrue(WavCodec.writeWavAtomically(target, pcm, 8000))
            assertArrayEquals(WavCodec.pcm16ToWav(pcm, 8000), target.readBytes())
            assertFalse(File(target.absolutePath + ".tmp").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun writeWavHeader_patchesSizeFields() {
        val dir = Files.createTempDirectory("wavheader").toFile()
        val target = File(dir, "stream.wav")
        try {
            target.writeBytes(ByteArray(WavCodec.WAV_HEADER_SIZE) + ByteArray(6))
            RandomAccessFile(target, "rw").use { raf ->
                WavCodec.writeWavHeader(raf, 22050, 6)
            }
            val buf = ByteBuffer.wrap(target.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(36 + 6, buf.getInt(4))
            assertEquals(6, buf.getInt(40))
            assertEquals(22050, buf.getInt(24))
        } finally {
            dir.deleteRecursively()
        }
    }
```

- [ ] **Step 2: 跑测试确认失败**

Run: `.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.WavCodecTest"`
Expected: 编译失败，`Unresolved reference: writeWavAtomically`。

- [ ] **Step 3: 用下面整份实现替换 `WavCodec.kt`**

```kotlin
package io.legado.app.help.readaloud.playback

import java.io.File
import java.io.RandomAccessFile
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
        val out = ByteArray(WAV_HEADER_SIZE + pcm.size)
        header(sampleRate, pcm.size).copyInto(out)
        pcm.copyInto(out, WAV_HEADER_SIZE)
        return out
    }

    /**
     * 原子落盘：先写 `<target>.tmp`，成功后 rename 到目标。
     * 进程被杀只会留下一个 .tmp，不会产生"长度合法但内容截断"的假缓存。
     */
    fun writeWavAtomically(target: File, pcm: ByteArray, sampleRate: Int): Boolean {
        target.parentFile?.mkdirs()
        val tmp = File(target.absolutePath + ".tmp")
        return runCatching {
            tmp.writeBytes(pcm16ToWav(pcm, sampleRate))
            runCatching { target.delete() }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            target.length() > WAV_HEADER_SIZE
        }.getOrElse {
            tmp.delete()
            false
        }
    }

    /** 就地回填 44 字节 RIFF 头（流式边写边落盘时用）。 */
    fun writeWavHeader(out: RandomAccessFile, sampleRate: Int, dataBytes: Int) {
        out.seek(0)
        out.write(header(sampleRate, dataBytes))
    }

    private fun header(sampleRate: Int, dataBytes: Int): ByteArray =
        ByteBuffer.allocate(WAV_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(36 + dataBytes)
            put("WAVE".toByteArray())
            put("fmt ".toByteArray())
            putInt(16)
            putShort(1.toShort())
            putShort(1.toShort())
            putInt(sampleRate)
            putInt(sampleRate * 2)
            putShort(2.toShort())
            putShort(16.toShort())
            put("data".toByteArray())
            putInt(dataBytes)
        }.array()
}
```

- [ ] **Step 4: 跑测试确认通过**

Run: `.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.WavCodecTest"`
Expected: `BUILD SUCCESSFUL`，4 个测试通过（原有 2 个 + 新增 2 个）。

- [ ] **Step 5: 提交**

```bash
git add app/src/main/java/io/legado/app/help/readaloud/playback/WavCodec.kt app/src/test/java/io/legado/app/help/readaloud/playback/WavCodecTest.kt
git commit -m "fix(piper): WAV 原子落盘并支持流式回填头"
```

---

### Task 5: 韵律层子句上限降到 60 + 暴露静音构造

**Files:**
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperProsodyRenderer.kt`
- Test: `app/src/test/java/io/legado/app/help/readaloud/playback/PiperProsodyRendererTest.kt`

**背景：** 120 字一句对 VITS 太长（语调平、首块延迟大）；流式合成需要按毫秒生成静音块，把 `msToSamples` 包成公开 API。

- [ ] **Step 1: 先加失败测试**

在 `PiperProsodyRendererTest.kt` 最后一个 `}` 之前追加：

```kotlin
    @Test
    fun `silence samples convert milliseconds`() {
        assertEquals(300, PiperProsodyRenderer.silenceSamples(300, 1000).size)
        assertEquals(0, PiperProsodyRenderer.silenceSamples(0, 1000).size)
    }

    @Test
    fun `long clause is split to at most 60 chars`() {
        val text = "一二三四五六七八九十".repeat(7) + "，结尾。"
        val clauses = PiperProsodyRenderer.splitClauses(text)
        assertTrue("clauses=$clauses", clauses.size >= 2)
        assertTrue("clauses=$clauses", clauses.all { it.length <= 60 })
    }
```

- [ ] **Step 2: 跑测试确认失败**

Run: `.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.PiperProsodyRendererTest"`
Expected: 编译失败，`Unresolved reference: silenceSamples`。

- [ ] **Step 3: 改常量**

在 `PiperProsodyRenderer.kt` 中把：

```kotlin
    private const val MAX_CLAUSE_CHARS = 120
```

替换为：

```kotlin
    /**
     * 单个子句的最大字数。VITS 对长句语调会发平，且首块回调延迟随字数线性增长；
     * 60 字在「停顿自然」与「推理次数/首声延迟」之间更平衡。
     */
    private const val MAX_CLAUSE_CHARS = 60
```

- [ ] **Step 4: 新增 `silenceSamples` 并用它替换内部数组构造**

在 `fun render(` 之前插入：

```kotlin
    /** 生成 [ms] 毫秒的静音 PCM（float32），供流式合成插入子句间停顿。 */
    fun silenceSamples(ms: Int, sampleRate: Int): FloatArray =
        FloatArray(msToSamples(ms, sampleRate))
```

然后把 `render` 里两处 `FloatArray(silence)` 改成 `silenceSamples(silenceMsFor(clause), sampleRate)` / `silenceSamples(trailingSilenceMs, sampleRate)`，并删掉重复的 `val silence = msToSamples(...)` 行。`render` 的对应片段最终应为：

```kotlin
            if (index < clauses.lastIndex) {
                val silence = silenceSamples(silenceMsFor(clause), sampleRate)
                if (silence.isNotEmpty()) {
                    pieces.add(silence)
                    total += silence.size
                }
            }
```

和

```kotlin
        if (trailingSilenceMs > 0) {
            val silence = silenceSamples(trailingSilenceMs, sampleRate)
            if (silence.isNotEmpty()) {
                pieces.add(silence)
                total += silence.size
            }
        }
```

- [ ] **Step 5: 跑测试确认通过**

Run: `.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.PiperProsodyRendererTest"`
Expected: `BUILD SUCCESSFUL`，9 个测试通过。

- [ ] **Step 6: 提交**

```bash
git add app/src/main/java/io/legado/app/help/readaloud/playback/PiperProsodyRenderer.kt app/src/test/java/io/legado/app/help/readaloud/playback/PiperProsodyRendererTest.kt
git commit -m "perf(piper): 子句上限降到 60 字并暴露静音构造"
```

---

### Task 6: 流式合成走韵律层（同时修缓存一致性与三份拷贝）

**Files:**
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperTtsFileSynthesizer.kt`（整份替换）
- Modify: `app/src/main/java/io/legado/app/service/HttpReadAloudService.kt`（3 处）
- Modify: `app/src/androidTest/java/io/legado/app/help/readaloud/playback/PiperStreamingSynthesizerTest.kt`

**背景：** 现在流式直接 `synthesizeWithCallback(整段)`，不切句不插停顿，却把这份音频写进带 `piper-prosody-v1` 的正式缓存文件 ⇒ 首次播放与重读听起来不一样。改完后两条路径共用同一套切句/停顿/逐句语速。

- [ ] **Step 1: 用下面整份实现替换 `PiperTtsFileSynthesizer.kt`**

```kotlin
package io.legado.app.help.readaloud.playback

import android.content.Context
import io.legado.app.constant.AppLog
import io.legado.app.domain.model.readaloud.SpeechRoleType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile

/**
 * Piper 合成输出 WAV 文件，供 HttpReadAloudService 的 ExoPlayer 播放。
 *
 * - 「同一引擎不可重入」的互斥在进程级 [PiperEnginePool]（sherpa 的 OfflineTts 非线程安全）；
 *   这里的 [semaphore] 只做节流：同一时刻只跑一个合成任务，避免 CPU/内存叠加。
 * - 流式与非流式都经过 [PiperProsodyRenderer]，保证「首段流式」与「缓存复用」听起来一致。
 */
class PiperTtsFileSynthesizer(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val semaphore = Semaphore(1)

    /** 合成一段文本为 WAV 文件（含韵律：切句/逐句语速/停顿）。modelKey 对应 [PiperModelManager.MODELS] 的 key。 */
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
                    WavCodec.writeWavAtomically(
                        target = output,
                        pcm = WavCodec.floatToPcm16(samples),
                        sampleRate = sampleRate,
                    )
                }.getOrElse {
                    if (it is CancellationException) throw it
                    AppLog.put("PiperTtsFileSynthesizer: 合成异常 ${it.localizedMessage}", it)
                    false
                }
            } ?: false
        }
    }

    /** 引擎生命周期归进程级池管理，这里无需释放。 */
    suspend fun close() = Unit

    /**
     * 流式合成：按韵律层切子句，逐子句流式产出 PCM，子句间/句末插入静音块，
     * 同时用临时文件 + rename 写出完整缓存（不会产生半截文件）。
     * onChunk 在 IO 线程同步回调，必须快速返回（通常投递到队列即可）。
     * 返回 true 表示至少产出一个块且完整缓存写成功。
     */
    suspend fun synthesizeStreaming(
        text: String,
        roleType: SpeechRoleType,
        emotion: String,
        baseSpeed: Float,
        trailingSilenceMs: Int,
        modelKey: String,
        chunkDir: File,
        fullOutput: File,
        onChunk: (index: Int, file: File) -> Unit,
    ): Boolean = semaphore.withPermit {
        withContext(Dispatchers.IO) {
            PiperEnginePool.withEngine(appContext, modelKey) { engine ->
                runCatching {
                    streamClauses(
                        engine = engine,
                        text = text,
                        roleType = roleType,
                        emotion = emotion,
                        baseSpeed = baseSpeed,
                        trailingSilenceMs = trailingSilenceMs,
                        chunkDir = chunkDir,
                        fullOutput = fullOutput,
                        onChunk = onChunk,
                    )
                }.getOrElse {
                    if (it is CancellationException) throw it
                    AppLog.put("PiperStreaming failed: ${it.localizedMessage}", it)
                    false
                }
            } ?: false
        }
    }

    private suspend fun streamClauses(
        engine: PiperEngine,
        text: String,
        roleType: SpeechRoleType,
        emotion: String,
        baseSpeed: Float,
        trailingSilenceMs: Int,
        chunkDir: File,
        fullOutput: File,
        onChunk: (index: Int, file: File) -> Unit,
    ): Boolean {
        val clauses = PiperProsodyRenderer.splitClauses(text)
        if (clauses.isEmpty()) return false
        chunkDir.mkdirs()
        val sampleRate = engine.sampleRate()
        val tmp = File(fullOutput.absolutePath + ".tmp")
        tmp.parentFile?.mkdirs()

        var index = 0
        var emitted = 0
        var writeFailed = false

        val complete = try {
            RandomAccessFile(tmp, "rw").use { full ->
                full.setLength(0)
                full.write(ByteArray(WavCodec.WAV_HEADER_SIZE))

                fun emit(samples: FloatArray) {
                    val pcm = WavCodec.floatToPcm16(samples)
                    full.write(pcm)
                    val chunk = File(chunkDir, "chunk_${index}.wav")
                    chunk.writeBytes(WavCodec.pcm16ToWav(pcm, sampleRate))
                    onChunk(index, chunk)
                    index++
                    emitted++
                }

                for ((clauseIndex, clause) in clauses.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val before = emitted
                    val callback = PiperChunkCallback { samples ->
                        try {
                            emit(samples)
                            1
                        } catch (t: Throwable) {
                            AppLog.put("PiperStreaming chunk failed: ${t.localizedMessage}", t)
                            writeFailed = true
                            0
                        }
                    }
                    engine.synthesizeWithCallback(
                        clause,
                        PiperProsodyRenderer.speedFor(clause, roleType, emotion, baseSpeed),
                        callback,
                    )
                    if (writeFailed) return@use false
                    if (emitted == before) {
                        AppLog.put("PiperStreaming 子句无音频，放弃整段: '${clause.take(30)}'")
                        return@use false
                    }
                    val gapMs = if (clauseIndex < clauses.lastIndex) {
                        PiperProsodyRenderer.silenceMsFor(clause)
                    } else {
                        trailingSilenceMs
                    }
                    if (gapMs > 0) {
                        emit(PiperProsodyRenderer.silenceSamples(gapMs, sampleRate))
                    }
                }
                val dataBytes = (full.length() - WavCodec.WAV_HEADER_SIZE).toInt()
                WavCodec.writeWavHeader(full, sampleRate, dataBytes)
                true
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }

        if (!complete) {
            tmp.delete()
            return false
        }
        runCatching { fullOutput.delete() }
        if (!tmp.renameTo(fullOutput)) {
            tmp.copyTo(fullOutput, overwrite = true)
            tmp.delete()
        }
        return true
    }
}
```

- [ ] **Step 2: 给 `HttpReadAloudService.FirstCueStream` 加上韵律参数**

把 `private data class FirstCueStream(...)` 整段替换为：

```kotlin
    private data class FirstCueStream(
        val cueIndex: Int,
        val text: String,
        val speakText: String,
        val voice: ReadAloudVoice,
        val roleType: SpeechRoleType,
        val emotion: String,
        val trailingSilenceMs: Int,
        val fileName: String,
        val cacheFile: File,
    )
```

- [ ] **Step 3: 在 `prepareFirstCueStreamingCandidate` 里算出这些参数**

把该方法体从 `val voice = voiceForCue(...)` 到 `return FirstCueStream(...)` 整段替换为：

```kotlin
        val cue = playbackQueue.cues.getOrNull(index)
        val voice = voiceForCue(playbackQueue, index, httpTts)
        if (voice.engineType != ReadAloudVoice.ENGINE_PIPER) return null
        val roleType = cue?.roleType ?: SpeechRoleType.Unknown
        // 与 synthesizeSingleCue 保持一致：有段落间隔时不再额外补句末静音。
        val trailingSilenceMs = if (readAloudSettings.ttsParagraphInterval > 0) {
            0
        } else {
            PiperProsodyRenderer.trailingSilenceMsFor(speakText, roleType)
        }
        val sourceKey = sourceKeyForCue(voice, cue, httpTts)
        val fileName = md5SpeakFileName(text, sourceKey = sourceKey, rateToken = rateTokenFor(voice))
        val cacheFile = getSpeakFileAsMd5(fileName)
        if (cacheFile.isFile && cacheFile.length() > WAV_HEADER_SIZE) return null
        return FirstCueStream(
            cueIndex = index,
            text = text,
            speakText = speakText,
            voice = voice,
            roleType = roleType,
            emotion = cue?.emotion.orEmpty(),
            trailingSilenceMs = trailingSilenceMs,
            fileName = fileName,
            cacheFile = cacheFile,
        )
```

- [ ] **Step 4: 改 `streamFirstCue` 的调用**

把方法开头的注释到 `val speed = 1f` 三行：

```kotlin
        // 首句流式保持 1×，用户语速由播放器承担（与缓存命名一致）。
        val speed = 1f
        val modelKey = stream.voice.engineId
```

替换为：

```kotlin
        // 首句流式与缓存复用走同一条韵律管线；语速恒为 1×，用户语速由播放器 setPlaybackSpeed 承担。
        val modelKey = stream.voice.engineId
```

再把 `piperTtsFileSynthesizer.synthesizeStreaming(...)` 的调用整段替换为：

```kotlin
        val ok = piperTtsFileSynthesizer.synthesizeStreaming(
            text = stream.speakText,
            roleType = stream.roleType,
            emotion = stream.emotion,
            baseSpeed = 1f,
            trailingSilenceMs = stream.trailingSilenceMs,
            modelKey = modelKey,
            chunkDir = chunkDir,
            fullOutput = stream.cacheFile,
        ) { chunkIndex, file ->
            channel.trySend(chunkIndex to file)
        }
```

- [ ] **Step 5: 更新仪器测试的调用**

把 `PiperStreamingSynthesizerTest.kt` 里的 `synthesizeStreaming(` 调用参数块替换为：

```kotlin
            synthesizer.synthesizeStreaming(
                text = text,
                roleType = io.legado.app.domain.model.readaloud.SpeechRoleType.Unknown,
                emotion = "",
                baseSpeed = 1f,
                trailingSilenceMs = 0,
                modelKey = modelKey,
                chunkDir = chunkDir,
                fullOutput = fullOutput,
            ) { _, file -> chunks += file }
```

- [ ] **Step 6: 编译主代码与仪器测试代码**

Run: `.\gradlew.bat :app:compileAppDebugKotlin`
Expected: `BUILD SUCCESSFUL`。

Run: `.\gradlew.bat :app:compileAppDebugAndroidTestKotlin`
Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 7: 提交**

```bash
git add app/src/main/java/io/legado/app/help/readaloud/playback/PiperTtsFileSynthesizer.kt app/src/main/java/io/legado/app/service/HttpReadAloudService.kt app/src/androidTest/java/io/legado/app/help/readaloud/playback/PiperStreamingSynthesizerTest.kt
git commit -m "fix(piper): 流式合成接入韵律层并原子写缓存"
```

---

### Task 7: 引擎池：每引擎互斥 + 失败冷却 + 低内存上限 + 内存紧张回收

**Files:**
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperEnginePool.kt`（整份替换）

**背景：**
- 互斥现在在 synthesizer 实例上；服务销毁重建的窗口里，新旧实例会同时调同一个 `OfflineTts.generate`（native use-after-free 风险）。互斥必须落在**引擎**上。
- `initErrors` 永久缓存 ⇒ 一次 OOM 就让模型整个进程生命周期不可用。加 60s 冷却。
- 两个引擎常驻（chaowen≈63MB 模型 + baker≈100MB）在低端机上是风险；低内存设备只缓存 1 个，并响应系统内存回调。

- [ ] **Step 1: 用下面整份实现替换 `PiperEnginePool.kt`**

```kotlin
package io.legado.app.help.readaloud.playback

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import io.legado.app.constant.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 进程级 Piper 引擎池。
 *
 * - 引擎按 modelKey 缓存于伴生单例，存活期与应用进程一致：朗读服务销毁重建不再重复加载模型。
 * - 同一引擎上的推理严格串行（[TrackedEngine.inferenceLock]）：sherpa 的 `OfflineTts` 单实例不可重入，
 *   而引擎是跨服务复用的，"谁在合成"不能只由 Service 侧的 Semaphore 保证。
 * - 内存治理：普通设备最多缓存 2 个；低内存设备 1 个。超限只淘汰空闲引擎（refCount == 0），
 *   系统内存紧张（[ComponentCallbacks2.onTrimMemory]）时清空所有空闲引擎。
 * - 初始化失败进入 60s 冷却，避免一次瞬时失败（OOM 等）让模型在整个进程生命周期内不可用。
 * - 锁只保护 map / 计数；引擎构造（数秒）在锁外进行。
 */
object PiperEnginePool {

    private const val MAX_CACHED_DEFAULT = 2
    private const val MAX_CACHED_LOW_RAM = 1

    /** 初始化失败后的重试冷却。 */
    private const val RETRY_AFTER_NANOS = 60_000_000_000L

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val engines = LinkedHashMap<String, TrackedEngine>()
    private val initErrors = mutableMapOf<String, InitError>()
    private val loading = mutableMapOf<String, Deferred<Result<PiperEngine>>>()

    private var maxCached = MAX_CACHED_DEFAULT
    private var tuned = false
    private var trimCallbackRegistered = false

    private class TrackedEngine(
        val engine: PiperEngine,
        var refCount: Int = 0,
        var lastUsedAt: Long = 0L,
    ) {
        /** sherpa 的 OfflineTts 单实例不可重入（非线程安全）。 */
        val inferenceLock = Mutex()
    }

    private class InitError(val atNanos: Long)

    private object TrimCallback : ComponentCallbacks2 {
        override fun onTrimMemory(level: Int) {
            if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) trimIdle()
        }

        override fun onLowMemory() = trimIdle()

        override fun onConfigurationChanged(newConfig: Configuration) = Unit
    }

    /**
     * 借出引擎执行 [block]，结束后释放引用计数并触发空闲淘汰。
     * 初始化失败或仍在失败冷却期内返回 null（不抛异常）。
     * [block] 声明为 suspend：流式合成需要在子句之间检查协程取消。
     * 注意：不要在 [block] 内对同一个 key 再次调用 [withEngine]（会自锁）。
     */
    suspend fun <T> withEngine(
        context: Context,
        key: String,
        block: suspend (PiperEngine) -> T,
    ): T? {
        val tracked = acquire(context.applicationContext, key) ?: return null
        return try {
            tracked.inferenceLock.withLock { block(tracked.engine) }
        } finally {
            release(key)
        }
    }

    private suspend fun acquire(context: Context, key: String): TrackedEngine? {
        tuneOnce(context)
        val inFlight = synchronized(lock) {
            engines[key]?.let {
                it.refCount++
                it.lastUsedAt = now()
                return it
            }
            initErrors[key]?.let { error ->
                if (now() - error.atNanos < RETRY_AFTER_NANOS) return null
                initErrors.remove(key)
            }
            loading[key] ?: scope.async { runCatching { PiperEngine(context, key) } }
                .also { loading[key] = it }
        }
        val result = inFlight.await()
        return synchronized(lock) {
            loading.remove(key)
            result.fold(
                onSuccess = { built ->
                    val tracked = engines.getOrPut(key) { TrackedEngine(built) }
                    if (tracked.engine !== built) {
                        // 理论上并发只会有一次构建；防御性回收重复实例。
                        runCatching { built.close() }
                    }
                    tracked.refCount++
                    tracked.lastUsedAt = now()
                    tracked
                },
                onFailure = {
                    val message = it.message ?: it.localizedMessage ?: "unknown"
                    initErrors[key] = InitError(now())
                    AppLog.put("PiperEngine($key) 初始化失败: $message", it)
                    null
                },
            )
        }
    }

    private fun release(key: String) {
        val victims = synchronized(lock) {
            val tracked = engines[key] ?: return
            tracked.refCount = (tracked.refCount - 1).coerceAtLeast(0)
            tracked.lastUsedAt = now()
            val snapshots = engines.map { (k, v) ->
                EngineEvictionPolicy.Snapshot(
                    key = k,
                    lastUsedAt = v.lastUsedAt,
                    refCount = v.refCount,
                )
            }
            EngineEvictionPolicy.keysToEvict(snapshots, maxCached)
                .mapNotNull { engines.remove(it) }
        }
        // 关闭放在锁外，避免 free() 阻塞其它线程的 map 操作。
        victims.forEach { runCatching { it.engine.close() } }
    }

    /** 立即释放所有空闲引擎（系统内存紧张时调用；使用中的引擎绝不会被关闭）。 */
    fun trimIdle() {
        val victims = synchronized(lock) {
            engines.filterValues { it.refCount == 0 }
                .keys
                .toList()
                .mapNotNull { engines.remove(it) }
        }
        victims.forEach { runCatching { it.engine.close() } }
    }

    /** 后台预热指定模型的引擎，供选择模型时提前调用。 */
    suspend fun prewarm(context: Context, key: String) {
        withContext(Dispatchers.IO) {
            runCatching { withEngine(context, key) { } }
                .onFailure { AppLog.put("PiperEnginePool 预热失败($key): ${it.localizedMessage}", it) }
        }
    }

    /**
     * 清除初始化失败冷却（例如用户重新开启 GPU 加速后需要重新探测）。
     *
     * 已成功加载的引擎保持不动：关闭它们可能与正在进行的合成冲突（原生层 use-after-free），
     * 因此 provider 变更对已加载模型只在进程重启后生效。
     */
    fun invalidate(key: String? = null) {
        synchronized(lock) {
            if (key == null) initErrors.clear() else initErrors.remove(key)
        }
    }

    private fun tuneOnce(context: Context) {
        if (tuned && trimCallbackRegistered) return
        synchronized(lock) {
            if (!tuned) {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                maxCached = if (am?.isLowRamDevice == true) MAX_CACHED_LOW_RAM else MAX_CACHED_DEFAULT
                tuned = true
            }
            if (!trimCallbackRegistered) {
                context.registerComponentCallbacks(TrimCallback)
                trimCallbackRegistered = true
            }
        }
    }

    private fun now(): Long = System.nanoTime()
}
```

- [ ] **Step 2: 编译**

Run: `.\gradlew.bat :app:compileAppDebugKotlin`
Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 3: 跑现有池相关单测（确保没破坏淘汰策略）**

Run: `.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.EngineEvictionPolicyTest"`
Expected: `BUILD SUCCESSFUL`，5 个测试通过。

- [ ] **Step 4: 提交**

```bash
git add app/src/main/java/io/legado/app/help/readaloud/playback/PiperEnginePool.kt
git commit -m "perf(piper): 引擎池下沉推理互斥、失败冷却与低内存回收"
```

---

### Task 8: 推理线程数按 CPU 核数收敛

**Files:**
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperModelManager.kt`
- Test: `app/src/test/java/io/legado/app/help/readaloud/playback/PiperModelManagerTest.kt`

**背景：** 现在固定 4 线程（`numThreadsOf` 兜底却是 2，自相矛盾）。4 线程在 4 核机上会和 ExoPlayer 解码抢 CPU。

- [ ] **Step 1: 先写失败测试**

创建 `app/src/test/java/io/legado/app/help/readaloud/playback/PiperModelManagerTest.kt`：

```kotlin
package io.legado.app.help.readaloud.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class PiperModelManagerTest {

    @Test
    fun `threads never exceed half of the cores`() {
        assertEquals(4, PiperModelManager.numThreadsFor(cap = 4, cores = 8))
        assertEquals(3, PiperModelManager.numThreadsFor(cap = 4, cores = 6))
        assertEquals(2, PiperModelManager.numThreadsFor(cap = 4, cores = 2))
        assertEquals(2, PiperModelManager.numThreadsFor(cap = 1, cores = 16))
    }

    @Test
    fun `unknown model falls back to the default cap`() {
        assert(PiperModelManager.numThreadsOf("not-a-model") >= 2)
    }
}
```

- [ ] **Step 2: 跑测试确认失败**

Run: `.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.PiperModelManagerTest"`
Expected: 编译失败，`Unresolved reference: numThreadsFor`。

- [ ] **Step 3: 改写线程数逻辑**

在 `PiperModelManager.kt` 中，把：

```kotlin
    fun kindOf(key: String): ModelKind =
        MODELS.firstOrNull { it.key == key }?.kind ?: ModelKind.VITS_ESPEAK

    fun numThreadsOf(key: String): Int =
        MODELS.firstOrNull { it.key == key }?.numThreads ?: 2
```

替换为：

```kotlin
    fun kindOf(key: String): ModelKind =
        MODELS.firstOrNull { it.key == key }?.kind ?: ModelKind.VITS_ESPEAK

    fun numThreadsOf(key: String): Int {
        val cap = MODELS.firstOrNull { it.key == key }?.numThreads ?: DEFAULT_NUM_THREADS
        return numThreadsFor(cap, CPU_CORES)
    }

    /** 纯函数：上限与核数决定实际线程数（至少 2，且不超过核数的一半，避免和播放线程抢 CPU）。 */
    internal fun numThreadsFor(cap: Int, cores: Int): Int =
        cap.coerceIn(2, maxOf(2, cores / 2))
```

并在 `object PiperModelManager {` 内、`const val ESPEAK_DATA` 附近加两个私有常量：

```kotlin
    /** 未知模型 key 的线程数上限。 */
    private const val DEFAULT_NUM_THREADS = 4
    private val CPU_CORES: Int = Runtime.getRuntime().availableProcessors()
```

同时把 `PiperModel` 里 `numThreads` 的注释改成：

```kotlin
        /** 推理线程数上限；实际线程数由 [numThreadsFor] 按 CPU 核数收敛。 */
        val numThreads: Int = 4,
```

- [ ] **Step 4: 跑测试确认通过**

Run: `.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.PiperModelManagerTest"`
Expected: `BUILD SUCCESSFUL`，2 个测试通过。

- [ ] **Step 5: 提交**

```bash
git add app/src/main/java/io/legado/app/help/readaloud/playback/PiperModelManager.kt app/src/test/java/io/legado/app/help/readaloud/playback/PiperModelManagerTest.kt
git commit -m "perf(piper): 推理线程数按 CPU 核数收敛"
```

---

### Task 9: 播放器面板：后端状态刷新 + 预热当前模型

**Files:**
- Modify: `app/src/main/java/io/legado/app/ui/book/readaloud/player/ReadAloudPlayerScreen.kt`

**背景：** `providerUsed` 只在进入组合时读一次，切模型后显示旧值；开 GPU 时只预热 `MODELS.first()`，选中的 baker 不会被探测。

- [ ] **Step 1: 传入选中的模型 key**

把 `PiperModelPicker` 末尾的：

```kotlin
        PiperEngineOptions()
```

替换为：

```kotlin
        PiperEngineOptions(currentModel = current)
```

- [ ] **Step 2: 整段替换 `PiperEngineOptions`**

```kotlin
/**
 * Piper 引擎选项：GPU(NNAPI) 加速开关 + 当前实际生效的推理后端展示。
 * NNAPI 默认关闭（部分设备初始化即原生崩溃）；切换开关会清除崩溃标记并重新探测。
 */
@Composable
private fun PiperEngineOptions(currentModel: String) {
    val context = LocalContext.current
    var nnapiEnabled by remember { mutableStateOf(PiperEngine.isNnapiEnabled(context)) }
    var providerUsed by remember { mutableStateOf(PiperEngine.lastProviderUsed) }

    // 引擎可能刚在别处（首次合成 / 切模型）加载完，进面板或切模型时同步一次真实后端。
    LaunchedEffect(currentModel) {
        providerUsed = PiperEngine.lastProviderUsed
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.piper_gpu_acceleration),
                style = LegadoTheme.typography.bodyMedium,
                color = LegadoTheme.colorScheme.onSurface,
            )
            Text(
                text = when {
                    !nnapiEnabled -> stringResource(R.string.piper_provider_off)
                    providerUsed == "nnapi" -> stringResource(R.string.piper_provider_nnapi)
                    else -> stringResource(R.string.piper_provider_fallback, providerUsed ?: "cpu")
                },
                style = LegadoTheme.typography.bodySmall,
                color = LegadoTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = nnapiEnabled,
            onCheckedChange = { enabled ->
                nnapiEnabled = enabled
                // 开关同时会清空所有模型的崩溃标记，等于"重新探测一次"。
                PiperEngine.setNnapiEnabled(context, enabled)
                if (enabled && currentModel.isNotBlank()) {
                    CoroutineScope(Dispatchers.IO).launch {
                        PiperEnginePool.prewarm(context, currentModel)
                        withContext(Dispatchers.Main) {
                            providerUsed = PiperEngine.lastProviderUsed
                        }
                    }
                }
            },
        )
    }
}
```

- [ ] **Step 3: 补 import**

在 `import kotlinx.coroutines.launch` 之后加一行：

```kotlin
import kotlinx.coroutines.withContext
```

（`Dispatchers`、`launch`、`LaunchedEffect` 文件里已有，不要重复添加。）

- [ ] **Step 4: 编译**

Run: `.\gradlew.bat :app:compileAppDebugKotlin`
Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 5: 提交**

```bash
git add app/src/main/java/io/legado/app/ui/book/readaloud/player/ReadAloudPlayerScreen.kt
git commit -m "fix(piper): 播放器面板刷新推理后端并预热当前模型"
```

---

### Task 10: 文档与项目事实同步

**Files:**
- Modify: `CHANGELOG.md`
- Modify: `skills/tts-native-crash-diagnosis/SKILL.md`

**背景：** 该 skill 写着"chaowen 不需要 lexicon/dictDir"，Task 3 之后这句话是错的；provider 自愈的 key 也变成了按模型隔离，后人踩坑成本很高。

- [ ] **Step 1: `CHANGELOG.md` 顶部插入一条**

在文件最后一个版本小节的**上方**（保持倒序）插入：

```markdown
## 未发布

- Piper 修复：provider 崩溃标记改为按模型隔离，全部后端被禁用时给出可恢复的提示而不是反复原生崩溃
- Piper 修复：VITS 模型同时传 lexicon 与 espeak dataDir，英文与生僻字不再被静音
- Piper 修复：首段流式播放接入韵律层，且缓存改为原子写入，半截 WAV 不会再被当成有效缓存
- Piper 优化：引擎级推理互斥下沉到引擎池，低内存设备只缓存一个模型并响应系统内存紧张
- Piper 优化：子句上限 120→60 字，推理线程数按 CPU 核数收敛
```

- [ ] **Step 2: 改 skill 里的模型配置事实**

在 `skills/tts-native-crash-diagnosis/SKILL.md` 的 `## 模型配置事实（勿再猜）` 小节，把这两条：

```markdown
- `xiao_ya` / `chaowen`：标准 piper（`.onnx.json` 里 `"espeak":{"voice":"zh"}`、pinyin），
  配置 = model + tokens + `dataDir=espeak-ng-data`，**不需要** lexicon/dictDir
```

替换为：

```markdown
- `chaowen`：标准 piper（`.onnx.json` 里 `"espeak":{"voice":"zh"}`、pinyin），目录自带
  `lexicon.txt`（68058 条中文词、无 ASCII 词条）且没有 `dict/`。正确配置 =
  model + tokens + **lexicon + `dataDir=espeak-ng-data`**：中文词条命中 lexicon，英文/生僻字
  由 espeak 兜 OOV（原生库日志 `Use espeak-ng to handle the OOV`）。
  只传 lexicon 不传 dataDir ⇒ 英文整词静音，这是实测过的坑。
```

并在 `## provider 自愈机制的坑` 小节末尾追加：

```markdown
崩溃标记已改为按模型隔离：`bad_<modelKey>_<provider>`、`last_attempt_<modelKey>`。
旧版本用的全局 `bad_<provider>` 会在启动时自动清除一次。
所有候选都被禁用时 `PiperEngine` 抛 Java 异常（带 diag 路径），**不会再尝试原生初始化**；
恢复入口是播放器-音色面板里的 GPU 加速开关（切换即清空所有模型标记）。
```

- [ ] **Step 3: 提交**

```bash
git add CHANGELOG.md skills/tts-native-crash-diagnosis/SKILL.md
git commit -m "docs(piper): 同步引擎加固后的事实与变更记录"
```

---

### Task 11: 全量验证

**Files:** 无（只跑命令）

- [ ] **Step 1: 全量 JVM 单测**

Run: `.\gradlew.bat test`
Expected: `BUILD SUCCESSFUL`。若失败，先修当前 Task 引入的问题，不要跳过。

- [ ] **Step 2: 编译 debug 主代码 + 仪器测试代码**

Run: `.\gradlew.bat :app:compileAppDebugKotlin :app:compileAppDebugAndroidTestKotlin`
Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 3: release 混淆构建（确认 R8 keep 规则未被破坏）**

Run: `cmd /c ".\gradlew.bat assembleAppRelease -Pksp.incremental=false"`
Expected: `BUILD SUCCESSFUL`，产物在 `app/build/outputs/apk/app/release/`。
（本地缺 `app/src/main/assets/piper/` 时跳过本步，并在汇报里写明"未验证 release"。）

- [ ] **Step 4: 设备手工验收清单（有设备才做，逐条记录）**

| # | 操作 | 期望 |
|---|---|---|
| 1 | 选「超雯」，朗读含英文的句子 | 英文不再是静音 |
| 2 | 连续朗读两页，退回重读第一页 | 重读与首次播放都有停顿，音质无跳变 |
| 3 | 朗读中杀掉进程再打开 | 不出现"播到一半就断"的缓存文件；无崩溃 |
| 4 | 播放器-音色面板开/关 GPU 加速各一次 | 面板第二行显示真实后端；关闭后保持 cpu/xnnpack |
| 5 | 超雯 ↔ Baker 来回切换 3 次 | 不闪退；切换后首句正常出声 |
| 6 | 后台播放 30 分钟后回前台 | 不 ANR；内存未被两个模型长期占满（可用 `adb shell dumpsys meminfo` 粗略确认） |

- [ ] **Step 5: 汇总差异**

Run: `git log --oneline -12`
Expected: 看到本计划 10 个 commit。

---

## 自检结论（计划作者已核对）

- **覆盖面**：P0-1→Task 1/2；P0-2→Task 3；P1-1→Task 5/6；P1-2→Task 4/6；P1-3→Task 7；P2-1→Task 7；P2-2→Task 7；P2-3→Task 3（只改注释与事实，不删资产，理由见下）；P2-4→Task 6；P2-5→Task 5；P2-6→Task 8；P2-7→Task 9；测试缺口→Task 1/8 + Task 7 的互斥设计。
- **P2-3 为什么不动资产**：`piper_lexicon/{chaowen,baker}.txt` 与模型目录里的 `lexicon.txt` 逐字节一致，删掉能省约 3.4MB（压缩后 ~1MB），但会让"不重建 235MB 模型包也能发词表修正"这条能力消失，而且 AGENTS.md 明确记录该资产是刻意入库的。因此只把误导性注释改成事实，并在 CI 之外保留覆盖能力。若后续确实要瘦身：删除 `app/src/main/assets/piper_lexicon/` 两个文件即可，代码无需改动（会自动回退到模型自带 lexicon）。
- **无占位符**：每个改动步骤都给出了可直接粘贴的完整代码或完整替换块。
- **命名一致性**：`PiperProviderPolicy.candidates/ALL`、`WavCodec.writeWavAtomically/writeWavHeader/WAV_HEADER_SIZE`、`PiperProsodyRenderer.silenceSamples`、`PiperModelManager.numThreadsFor`、`TrackedEngine.inferenceLock`、`PiperEnginePool.trimIdle` 在各 Task 之间一致。
