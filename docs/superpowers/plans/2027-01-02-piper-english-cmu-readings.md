# Piper 内置模型英文转写（CMUdict 全量）Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在不新增 TTS 模型的前提下，用完整 CMUdict（126k+ 词）离线编译出英文→中文近似读音词典，让内置 Piper 中文模型（chaowen / Baker）可以自然地朗读英文单词、人名、地名与缩写。

**Architecture:** 构建期用 Python 脚本把 `cmudict.dict` 的 ARPAbet 音素按固定规则映射为拼音音节并落成单字，生成 `word<TAB>reading` 的 `piper_english/readings.tsv`（约 127k 条、2.7MB）。运行期只做一次懒加载解析为只读 Map；`PiperTextNormalizer.readEnglish()` 按「固定词表 → 精确专名（保留大小写）→ 全大写逐字母 → 小写/大小写折叠查词典 → 连字符拆分 → 兜底逐字母」分层处理。词典加载失败时保持旧行为（固定词表 + 逐字母），不影响合成。

**Tech Stack:** Kotlin/JVM（Android app module，无新依赖）、JUnit4、Python 3（仅资产生成，不参与 APK 构建）。

---

## 关键设计决定

1. **全量 CMUdict，离线编译**：运行时不再实现 G2P，直接查 `Map<String, String>`；启动/首次朗读开销是读 2.7MB TSV，解析一次后常驻。APK 内文本资源会被压缩，实际包体增量远小于 2.7MB。源词典放 `tools/piper_english/cmudict.dict`（不参与 APK 打包，仅用于复现资产）；运行资产放 `app/src/main/assets/piper_english/readings.tsv`。
2. **字符合法性**：生成脚本从 `chaowen/lexicon.txt` 取音节→单字映射（人工 override 优先），并用 `chaowen/lexicon.txt` + `baker/lexicon.txt` 双向校验：输出中每个汉字都必须存在于两个模型的 lexicon 中，保证两个模型都不会因 OOV 丢字。
3. **分层匹配顺序**（`PiperTextNormalizer.readEnglish`）：
   1. `ENGLISH_READINGS` 固定词表（保留旧测试行为并新增按词读缩写）；
   2. 资产精确大小写查词（支持 `John`/`John's`/`JOHN` 等专名与所有格）；
   3. 全大写字母串（含单字母）：逐字母读，保持 `ZTE`/`CPU`/`A股`/`3D` 等旧行为；
   4. 转小写后查资产（普通英文词、缩写、`don't` 等）；
   5. 含连字符的词按 `-` 拆分后递归查词（覆盖资产的复合词）；
   6. 去掉撇号后再查一次，最后回退逐字母。
4. **契约保持**：`PiperTextNormalizer.normalize()` 签名不变、`sanitize()` 不变、`isSupported()` 保留拉丁字母不变（否则预处理阶段会误删英文）；数字/单位/电话等规则顺序不变。`PiperEngine.prepareText()` 仅在首次调用时确保词典加载，失败记录一次日志后继续走旧逻辑。
5. **可测试性**：`EnglishReadingDictionary` 不依赖 Android `Context`，接受 `InputStream`，单测可从 asset 文件路径加载；`PiperTextNormalizer` 仍为纯静态入口，单测直接 `normalize()`。

## File Structure

- Create: `tools/piper_english/cmudict.dict` — 上游 CMUdict 全量源文件（3,618,488 bytes，SHA256 见 Task 1）。
- Create: `tools/piper_english/NOTICE.md` — 来源、版本、SHA256 与许可说明。
- Create: `tools/piper_english/build_readings.py` — 离线生成脚本（完整代码见 Appendix A）。
- Create: `app/src/main/assets/piper_english/readings.tsv` — 生成后的运行词典（约 2.7MB，127k 条）。
- Create: `app/src/main/java/io/legado/app/help/readaloud/playback/EnglishReadingDictionary.kt` — 懒加载、线程安全、只读查词。
- Create: `app/src/test/java/io/legado/app/help/readaloud/playback/EnglishTransliterationTest.kt` — 新行为与资产完整性回归测试。
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperTextNormalizer.kt` — 固定词表扩充、`readEnglish` 分层查词。
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperEngine.kt` — `prepareText()` 前确保英文词典加载。

---

## Task 1: 引入 CMUdict 源文件、生成脚本与运行词典资产

**Files:**
- Create: `tools/piper_english/cmudict.dict`
- Create: `tools/piper_english/NOTICE.md`
- Create: `tools/piper_english/build_readings.py`
- Create: `app/src/main/assets/piper_english/readings.tsv`

- [ ] **Step 1: 建分支并准备源词典**

Run:
```powershell
git checkout -b feat/piper-english-cmudict
$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'
New-Item -ItemType Directory -Force tools\piper_english | Out-Null
$local = 'C:\Users\xyz24\AppData\Local\Temp\opencode\cmudict.dict'
if (-not (Test-Path $local)) {
  Invoke-WebRequest -Uri 'https://raw.githubusercontent.com/cmusphinx/cmudict/master/cmudict.dict' -OutFile $local
}
Get-FileHash $local -Algorithm SHA256
```
Expected SHA256: `81917843C7F44CE2B094AC63873C2C7A4CF802040792C455BA3CA406891C3D22`；文件大小 `3618488` bytes。
如果哈希不符，停止并确认上游文件变化，不要继续生成。

- [ ] **Step 2: 复制源文件并写 NOTICE**

Run:
```powershell
Copy-Item 'C:\Users\xyz24\AppData\Local\Temp\opencode\cmudict.dict' tools\piper_english\cmudict.dict -Force
```
创建 `tools/piper_english/NOTICE.md`，内容如下：
```markdown
# CMUdict

Source: https://github.com/cmusphinx/cmudict (`master`, `cmudict.dict`)
Retrieved: 2027-01-02
SHA-256: 81917843C7F44CE2B094AC63873C2C7A4CF802040792C455BA3CA406891C3D22
Size: 3618488 bytes
License: BSD-style license, see the upstream `LICENSE` file in the cmudict repository.

`cmudict.dict` is used only at authoring time to generate
`app/src/main/assets/piper_english/readings.tsv`. The generated reading table is a
derived work for Chinese TTS pronunciation approximation.
```

- [ ] **Step 3: 创建生成脚本**

创建 `tools/piper_english/build_readings.py`，完整内容见 **Appendix A**。

- [ ] **Step 4: 生成运行资产**

Run:
```powershell
python -X utf8 tools\piper_english\build_readings.py `
  --cmu tools\piper_english\cmudict.dict `
  --lexicon app\src\main\assets\piper\chaowen\lexicon.txt `
  --out app\src\main\assets\piper_english\readings.tsv `
  --validate app\src\main\assets\piper\chaowen\lexicon.txt `
  --validate app\src\main\assets\piper\baker\lexicon.txt
```
Expected stdout:
```text
entries=127084 bytes=2764876 used_syllables=212
```
如果字符校验失败，脚本会报 `Characters missing from ...`，必须修 `SYLLABLE_OVERRIDES` 或候选字选择，不能放宽校验。

- [ ] **Step 5: 抽查资产内容**

Run:
```powershell
Get-Content app\src\main\assets\piper_english\readings.tsv -TotalCount 5
Select-String -Path app\src\main\assets\piper_english\readings.tsv -Pattern '^machine\t'
Select-String -Path app\src\main\assets\piper_english\readings.tsv -Pattern '^John\t'
Select-String -Path app\src\main\assets\piper_english\readings.tsv -Pattern '^Monday\t'
```
Expected keys/values:
- `machine\t么辛`
- `John\t约翰`
- `Monday\t星期一`
- 文件总行数 `127084`，无 BOM（UTF-8），无空 reading。

- [ ] **Step 6: Commit**

```powershell
git add tools/piper_english app/src/main/assets/piper_english/readings.tsv
git commit -m "feat(piper): add CMUdict-derived English reading dictionary"
```

---

## Task 2: 先写失败测试（TDD 红灯）

**Files:**
- Create: `app/src/test/java/io/legado/app/help/readaloud/playback/EnglishTransliterationTest.kt`

- [ ] **Step 1: 写测试文件**

```kotlin
package io.legado.app.help.readaloud.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File

/**
 * 英文转写回归测试：固定词表、CMUdict 资产、专名译法、全大写缩写、连字符/所有格。
 * 运行前通过 asset 文件加载词典，不依赖 Android Context，也不依赖真机模型目录。
 */
class EnglishTransliterationTest {

    @Test
    fun englishWordsUseCmuReadings() {
        assertEquals("么辛", normalize("machine"))
        assertEquals("西斯特姆", normalize("system"))
        assertEquals("普罗杰克特", normalize("project"))
        assertEquals("克姆普优特尔", normalize("computer"))
        assertEquals("赫楼", normalize("hello"))
        assertEquals("沃尔德", normalize("world"))
        assertEquals("因夫尔梅谢恩", normalize("information"))
    }

    @Test
    fun properNamesUseConventionalTranslations() {
        assertEquals("约翰和玛丽", normalize("John和Mary"))
        assertEquals("史密斯在伦敦", normalize("Smith在伦敦"))
        assertEquals("爱丽丝和大卫", normalize("Alice和David"))
        assertEquals("星期一", normalize("Monday"))
        assertEquals("一月", normalize("January"))
        assertEquals("五月", normalize("May"))
        assertEquals("英语", normalize("English"))
        assertEquals("约翰兹", normalize("John's"))
        assertEquals("多恩特", normalize("don't"))
    }

    @Test
    fun acronymsAndMixedTextStayNatural() {
        assertEquals("桑克 优", normalize("Thank you"))
        assertEquals("诶爱和西屁优", normalize("AI和CPU"))
        assertEquals("恩必诶和纳萨", normalize("NBA和NASA"))
        assertEquals("托福和贼德提伊", normalize("TOEFL和ZTE"))
        assertEquals("威尔诺恩", normalize("well-known"))
        assertEquals("蒂谢尔特", normalize("T-shirt"))
        assertEquals("歪菲", normalize("Wi-Fi"))
    }

    @Test
    fun dictionaryAssetIsCompleteAndChineseOnly() {
        val file = assetFile("piper_english/readings.tsv")
        var entries = 0
        file.bufferedReader(Charsets.UTF_8).use { reader ->
            reader.forEachLine { line ->
                if (line.isBlank()) return@forEachLine
                val tab = line.indexOf('\t')
                assertTrue("bad line: $line", tab > 0)
                val word = line.substring(0, tab)
                val reading = line.substring(tab + 1)
                assertTrue("empty word: $line", word.isNotEmpty())
                assertTrue("empty reading: $line", reading.isNotEmpty())
                assertFalse(
                    "ascii letters in reading: $line",
                    reading.any { it in 'a'..'z' || it in 'A'..'Z' },
                )
                entries++
            }
        }
        assertTrue("too few entries: $entries", entries > 100_000)
    }

    private fun normalize(text: String) = PiperTextNormalizer.normalize(text)

    companion object {
        private fun assetFile(relative: String): File {
            val candidates = listOf(
                File("src/main/assets/$relative"),
                File("app/src/main/assets/$relative"),
            )
            return candidates.firstOrNull { it.isFile }
                ?: error("asset not found: $relative (cwd=${File(".").absolutePath})")
        }

        @JvmStatic
        @BeforeClass
        fun loadDictionary() {
            val size = EnglishReadingDictionary.load(
                assetFile("piper_english/readings.tsv").inputStream()
            )
            check(size > 100_000) { "dictionary too small: $size" }
        }
    }
}
```

- [ ] **Step 2: 运行测试确认红灯**

Run:
```powershell
$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'
.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.EnglishTransliterationTest"
```
Expected: FAIL，编译错误包含 `Unresolved reference: EnglishReadingDictionary`（此时还没实现运行时代码）。若因为其他原因失败，先修到只剩这个预期错误。

---

## Task 3: 实现词典加载器与英文转写分层逻辑

**Files:**
- Create: `app/src/main/java/io/legado/app/help/readaloud/playback/EnglishReadingDictionary.kt`
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperTextNormalizer.kt`

- [ ] **Step 1: 创建 `EnglishReadingDictionary.kt`**

```kotlin
package io.legado.app.help.readaloud.playback

import java.io.BufferedReader
import java.io.InputStream

/**
 * 英文词 -> 中文近似读音词典，由 CMUdict 离线生成（assets/piper_english/readings.tsv）。
 *
 * 首次需要时懒加载，只读、线程安全。加载失败后保留失败状态并返回 failure，
 * 调用方自行回退到逐字母朗读；不会阻塞或中断 TTS 合成。
 */
object EnglishReadingDictionary {

    private const val MIN_EXPECTED_ENTRIES = 100_000

    @Volatile
    private var readings: Map<String, String>? = null

    @Volatile
    private var loadError: Throwable? = null

    /** 生产环境入口：只加载一次；失败后直接复用失败结果，避免每次合成重复读资产。 */
    internal fun ensureLoaded(open: () -> InputStream): Result<Int> {
        readings?.let { return Result.success(it.size) }
        loadError?.let { return Result.failure(it) }
        synchronized(this) {
            readings?.let { return Result.success(it.size) }
            loadError?.let { return Result.failure(it) }
            return runCatching {
                open().bufferedReader(Charsets.UTF_8).use { reader -> load(reader) }
            }.onFailure { loadError = it }
        }
    }

    /** 单测/工具直接加载；解析成功前不覆盖已有词典。 */
    fun load(input: InputStream): Int =
        input.bufferedReader(Charsets.UTF_8).use { reader -> load(reader) }

    private fun load(reader: BufferedReader): Int {
        val parsed = HashMap<String, String>(160_000)
        reader.forEachLine { line ->
            val tab = line.indexOf('\t')
            if (tab <= 0) return@forEachLine
            val word = line.substring(0, tab)
            val reading = line.substring(tab + 1).trim()
            if (word.isNotEmpty() && reading.isNotEmpty()) {
                parsed[word] = reading
            }
        }
        check(parsed.size >= MIN_EXPECTED_ENTRIES) {
            "english dictionary too small: ${parsed.size}"
        }
        readings = parsed
        loadError = null
        return parsed.size
    }

    fun lookup(word: String): String? = readings?.get(word)

    fun size(): Int = readings?.size ?: 0
}
```

- [ ] **Step 2: 扩充 `ENGLISH_READINGS` 固定词表**

在 `PiperTextNormalizer.kt` 的 `ENGLISH_READINGS` map 末尾（保留所有现有条目不动），把结尾：
```kotlin
        "tesla" to "特斯拉", "nasa" to "纳萨", "siri" to "西里", "apple" to "阿婆",
    )
```
改为：
```kotlin
        "tesla" to "特斯拉", "nasa" to "纳萨", "siri" to "西里", "apple" to "阿婆",
        // 按词读的常见缩写/首字母缩写词（普通全大写缩写仍走逐字母）
        "nato" to "纳托", "toefl" to "托福", "aids" to "艾滋病", "opec" to "欧佩克",
        "unesco" to "尤内斯科", "unicef" to "尤尼塞夫", "fifa" to "国际足联",
        "uefa" to "欧足联", "iso" to "伊索", "jpeg" to "杰佩格", "gif" to "吉夫",
        "asap" to "阿萨普",
    )
```

- [ ] **Step 3: 重写 `readEnglish` 为分层查词**

把 `PiperTextNormalizer.kt` 中现有 `readEnglish` 整个函数：
```kotlin
    private fun readEnglish(word: String): String {
        val key = word.lowercase(Locale.ROOT)
            .replace("-", "")
            .replace("'", "")
            .replace("’", "")
        ENGLISH_READINGS[key]?.let { return it }
        return buildString(word.length * 2) {
            for (c in word) {
                when {
                    c in 'a'..'z' -> append(LETTER_READINGS[c])
                    c in 'A'..'Z' -> append(LETTER_READINGS[c.lowercaseChar()])
                    c in '0'..'9' -> append(YEAR_DIGITS[c - '0'])
                }
            }
        }
    }
```
替换为：
```kotlin
    private fun readEnglish(word: String): String {
        val exact = if ('’' in word) word.replace('’', '\'') else word
        val compact = exact.lowercase(Locale.ROOT)
            .replace("-", "")
            .replace("'", "")
        ENGLISH_READINGS[compact]?.let { return it }

        // 资产里保存了精确大小写的专名/全大写人名（John/JOHN/John's），优先于缩写规则。
        EnglishReadingDictionary.lookup(exact)?.let { return it }
        if (isUpperCaseWord(exact)) return spellEnglishLetters(exact)

        val lower = exact.lowercase(Locale.ROOT)
        EnglishReadingDictionary.lookup(lower)?.let { return it }

        if (exact.contains('-')) {
            val parts = exact.split('-').filter { it.isNotEmpty() }
            if (parts.size > 1) {
                return parts.joinToString("") { readEnglish(it) }
            }
        }

        val withoutApostrophe = lower.replace("'", "")
        if (withoutApostrophe != lower) {
            EnglishReadingDictionary.lookup(withoutApostrophe)?.let { return it }
        }
        return spellEnglishLetters(exact)
    }

    private fun isUpperCaseWord(word: String): Boolean =
        word.isNotEmpty() && word.all { it in 'A'..'Z' }

    private fun spellEnglishLetters(word: String): String =
        buildString(word.length * 2) {
            for (c in word) {
                when {
                    c in 'a'..'z' -> append(LETTER_READINGS[c])
                    c in 'A'..'Z' -> append(LETTER_READINGS[c.lowercaseChar()])
                    c in '0'..'9' -> append(YEAR_DIGITS[c - '0'])
                }
            }
        }
```

- [ ] **Step 4: 运行新测试与现有规范化测试**

Run:
```powershell
$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'
.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.EnglishTransliterationTest" --tests "io.legado.app.help.readaloud.playback.PiperTextNormalizerTest"
```
Expected: PASS（两个测试类全部通过）。若固定词表/资产输出与测试期望不一致，以 Task 1 资产实际输出为准修实现，不要删旧测试。

- [ ] **Step 5: Commit**

```powershell
git add app/src/main/java/io/legado/app/help/readaloud/playback/EnglishReadingDictionary.kt `
  app/src/main/java/io/legado/app/help/readaloud/playback/PiperTextNormalizer.kt `
  app/src/test/java/io/legado/app/help/readaloud/playback/EnglishTransliterationTest.kt
git commit -m "feat(piper): use CMUdict readings for English text"
```

---

## Task 4: 接入 `PiperEngine.prepareText()` 懒加载

**Files:**
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperEngine.kt`

- [ ] **Step 1: 增加加载状态字段**

在 `PiperEngine` 类字段区：
```kotlin
    private val appContext = context.applicationContext
    private val tts: OfflineTts
```
下方增加：
```kotlin
    @Volatile
    private var englishDictionaryChecked = false
```

- [ ] **Step 2: 在 `prepareText()` 前确保词典已加载**

把现有：
```kotlin
    private fun prepareText(text: String): String {
        val normalized = PiperTextNormalizer.normalize(text)
```
改为：
```kotlin
    private fun prepareText(text: String): String {
        ensureEnglishDictionary()
        val normalized = PiperTextNormalizer.normalize(text)
```
并在 `prepareText()` 后面新增：
```kotlin
    private fun ensureEnglishDictionary() {
        if (englishDictionaryChecked) return
        synchronized(this) {
            if (englishDictionaryChecked) return
            englishDictionaryChecked = true
            EnglishReadingDictionary.ensureLoaded {
                appContext.assets.open(ENGLISH_DICTIONARY_ASSET)
            }.onFailure {
                AppLog.put("PiperEngine 英文词典加载失败，回退逐字母朗读: ${it.localizedMessage}", it)
            }
        }
    }
```

- [ ] **Step 3: 增加资产常量**

在 `companion object {` 内、`private const val PREFS_NAME = "piper_tts_providers"` 旁添加：
```kotlin
        private const val ENGLISH_DICTIONARY_ASSET = "piper_english/readings.tsv"
```

- [ ] **Step 4: 编译并跑 playback 相关全部单测**

Run:
```powershell
$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'
.\gradlew.bat :app:compileAppDebugKotlin
.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.*"
```
Expected: BUILD SUCCESSFUL；`PiperTextNormalizerTest`、`EnglishTransliterationTest`、`PiperLexiconTest` 全绿。

- [ ] **Step 5: Commit**

```powershell
git add app/src/main/java/io/legado/app/help/readaloud/playback/PiperEngine.kt
git commit -m "feat(piper): lazy load English reading dictionary before synthesis"
```

---

## Task 5: 全量验证与收尾

**Files:**
- Verify only（无需改动）

- [ ] **Step 1: 运行整个 JVM 单测**

Run:
```powershell
$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'
.\gradlew.bat test
```
Expected: BUILD SUCCESSFUL，无失败测试。不要用 `--offline`。

- [ ] **Step 2: 检查工作区与资产**

Run:
```powershell
git status --short
(Get-Item app\src\main\assets\piper_english\readings.tsv).Length
(Get-Content app\src\main\assets\piper_english\readings.tsv | Measure-Object -Line).Lines
```
Expected: 干净工作区；`readings.tsv` 为 `2764876` bytes、`127084` 行（若生成输出略有差异以 Task 1 实际输出为准并保持测试一致）。

- [ ] **Step 3: 在真机试听后按反馈调专名表**

可选（不作阻塞项）：在 `NAME_OVERRIDES` 增补书库高频人名/地名，重跑 Task 1 Step 4，再跑 Task 5 Step 1。新增条目必须遵守“输出字存在于 chaowen 与 baker lexicon”的校验。

---

## Appendix A: `tools/piper_english/build_readings.py`

完整文件内容如下：

```python
#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Compile CMUdict into Chinese transliteration readings for Piper zh models."""
import argparse
import io
import re
import sys
from collections import defaultdict
from pathlib import Path

ARPABET_VOWELS = {
    'AA', 'AE', 'AH', 'AO', 'AW', 'AY', 'EH', 'ER', 'EY',
    'IH', 'IY', 'OW', 'OY', 'UH', 'UW',
}

STANDALONE = {
    'B': '布', 'P': '普', 'D': '德', 'T': '特', 'G': '格', 'K': '克', 'F': '夫',
    'V': '夫', 'S': '斯', 'Z': '兹', 'SH': '希', 'ZH': '热', 'CH': '奇', 'JH': '吉',
    'TH': '斯', 'DH': '兹', 'HH': '赫', 'L': '尔', 'M': '姆', 'N': '恩', 'NG': '恩',
    'W': '伍', 'Y': '伊', 'R': '尔',
}

CONS_LETTER = {
    'B': 'b', 'P': 'p', 'M': 'm', 'F': 'f', 'D': 'd', 'T': 't',
    'N': 'n', 'L': 'l', 'G': 'g', 'K': 'k', 'HH': 'h', 'V': 'w',
    'W': 'w', 'Y': 'y', 'R': 'l', 'S': 's', 'Z': 'z', 'SH': 'x',
    'ZH': 'r', 'CH': 'q', 'JH': 'j', 'TH': 's', 'DH': 'd',
}

# 人工挑选的高频音节用字；未列出的音节从 chaowen lexicon 中自动选取合法单字。
SYLLABLE_OVERRIDES = {
    'a': '阿', 'ai': '爱', 'an': '安', 'ang': '昂', 'ao': '奥',
    'ba': '巴', 'bai': '拜', 'ban': '班', 'bang': '邦', 'bao': '鲍', 'bei': '贝',
    'ben': '本', 'beng': '崩', 'bi': '比', 'bian': '边', 'biao': '标', 'bie': '别',
    'bin': '宾', 'bing': '冰', 'bo': '博', 'bu': '布',
    'pa': '帕', 'pai': '派', 'pan': '潘', 'pang': '庞', 'pao': '抛', 'pei': '佩',
    'peng': '彭', 'pi': '皮', 'pian': '片', 'piao': '漂', 'pie': '撇',
    'pin': '品', 'ping': '平', 'po': '珀', 'pu': '普',
    'ma': '马', 'mai': '迈', 'man': '曼', 'mang': '芒', 'mao': '毛', 'me': '么',
    'mei': '梅', 'men': '门', 'meng': '蒙', 'mi': '米', 'mian': '棉', 'miao': '苗',
    'mie': '灭', 'min': '民', 'ming': '明', 'miu': '缪', 'mo': '莫', 'mou': '谋',
    'mu': '穆', 'm': '姆',
    'fa': '法', 'fan': '凡', 'fang': '方', 'fei': '菲', 'fen': '芬', 'feng': '冯',
    'fo': '佛', 'fu': '夫',
    'da': '达', 'dai': '戴', 'dan': '丹', 'dang': '当', 'dao': '道', 'de': '德',
    'den': '登', 'deng': '邓', 'di': '迪', 'dian': '典', 'diao': '迪奥',
    'die': '迭', 'ding': '丁', 'diu': '丢', 'dong': '东', 'dou': '杜', 'du': '杜',
    'duan': '杜安', 'dui': '杜伊', 'dun': '敦', 'duo': '多',
    'ta': '塔', 'tai': '泰', 'tan': '坦', 'tang': '唐', 'tao': '陶', 'te': '特',
    'teng': '滕', 'ti': '蒂', 'tian': '天', 'tiao': '提奥', 'tie': '铁', 'ting': '廷',
    'tong': '通', 'tou': '托', 'tu': '图', 'tuan': '图安', 'tui': '推', 'tun': '吞',
    'tuo': '托',
    'na': '娜', 'nai': '奈', 'nan': '南', 'nang': '囊', 'nao': '瑙', 'ne': '呢',
    'nei': '内', 'nen': '嫩', 'neng': '能', 'ni': '尼', 'nian': '年', 'niang': '娘',
    'niao': '尼奥', 'nie': '涅', 'nin': '宁', 'ning': '宁', 'niu': '纽', 'nong': '农',
    'nou': '诺', 'nu': '努', 'nuan': '暖', 'nuo': '诺',
    'la': '拉', 'lai': '莱', 'lan': '兰', 'lang': '朗', 'lao': '劳', 'le': '勒',
    'lei': '雷', 'leng': '冷', 'li': '丽', 'lia': '莉亚', 'lian': '连', 'liang': '良',
    'liao': '廖', 'lie': '列', 'lin': '林', 'ling': '灵', 'liu': '刘', 'lo': '洛',
    'long': '龙', 'lou': '楼', 'lu': '卢', 'luan': '卢安', 'lun': '伦', 'luo': '罗',
    'lv': '吕',
    'ga': '嘎', 'gai': '盖', 'gan': '甘', 'gang': '冈', 'gao': '高', 'ge': '格',
    'gei': '盖', 'gen': '根', 'geng': '庚', 'gong': '贡', 'gou': '够', 'gu': '古',
    'gua': '瓜', 'guai': '盖', 'guan': '关', 'guang': '光', 'gui': '圭', 'gun': '滚',
    'guo': '果',
    'ka': '卡', 'kai': '凯', 'kan': '坎', 'kang': '康', 'kao': '考', 'ke': '克',
    'ken': '肯', 'keng': '坑', 'kong': '孔', 'kou': '寇', 'ku': '库', 'kua': '夸',
    'kuai': '快', 'kuan': '宽', 'kuang': '匡', 'kui': '奎', 'kun': '昆', 'kuo': '阔',
    'ha': '哈', 'hai': '海', 'han': '汉', 'hang': '杭', 'hao': '豪', 'he': '赫',
    'hei': '黑', 'hen': '痕', 'heng': '亨', 'hong': '洪', 'hou': '侯', 'hu': '胡',
    'hua': '华', 'huai': '怀', 'huan': '环', 'huang': '黄', 'hui': '惠', 'hun': '魂',
    'huo': '霍',
    'ji': '吉', 'jia': '贾', 'jian': '简', 'jiang': '江', 'jiao': '乔', 'jie': '杰',
    'jin': '金', 'jing': '京', 'jiong': '琼', 'jiu': '久', 'ju': '居', 'juan': '娟',
    'jue': '觉', 'jun': '君',
    'qi': '奇', 'qia': '恰', 'qian': '钱', 'qiang': '强', 'qiao': '乔', 'qie': '切',
    'qin': '钦', 'qing': '青', 'qiong': '琼', 'qiu': '丘', 'qu': '趋', 'quan': '全',
    'que': '奎', 'qun': '群',
    'xi': '西', 'xia': '夏', 'xian': '先', 'xiang': '香', 'xiao': '肖', 'xie': '谢',
    'xin': '辛', 'xing': '星', 'xiong': '雄', 'xiu': '修', 'xu': '许', 'xuan': '轩',
    'xue': '雪', 'xun': '勋',
    'zha': '扎', 'zhai': '扎伊', 'zhan': '詹', 'zhang': '张', 'zhao': '赵',
    'zhe': '哲', 'zhen': '珍', 'zheng': '郑', 'zhi': '芝', 'zhong': '钟',
    'zhou': '周', 'zhu': '朱', 'zhua': '朱安', 'zhuai': '拽', 'zhuan': '专',
    'zhuang': '庄', 'zhui': '朱伊', 'zhun': '准', 'zhuo': '卓',
    'za': '匝', 'zai': '宰', 'zan': '赞', 'zang': '脏', 'zao': '早', 'ze': '泽',
    'zei': '贼', 'zen': '怎', 'zeng': '增', 'zi': '兹', 'zong': '宗', 'zou': '走',
    'zu': '祖', 'zuan': '祖安', 'zui': '祖伊', 'zun': '尊', 'zuo': '佐',
    'ca': '察', 'cai': '蔡', 'can': '坎', 'cang': '仓', 'cao': '曹', 'ce': '策',
    'cen': '岑', 'ceng': '曾', 'ci': '茨', 'cong': '聪', 'cou': '凑', 'cu': '库',
    'cuan': '库安', 'cui': '崔', 'cun': '村', 'cuo': '库奥',
    'sa': '萨', 'sai': '赛', 'san': '三', 'sang': '桑', 'sao': '搔', 'se': '瑟',
    'sen': '森', 'seng': '僧', 'si': '斯', 'song': '松', 'sou': '索', 'su': '苏',
    'suan': '苏安', 'sui': '隋', 'sun': '孙', 'suo': '索',
    'ra': '拉', 'ran': '兰', 'rang': '瓤', 'rao': '饶', 're': '热', 'ren': '任',
    'reng': '任', 'ri': '日', 'rong': '荣', 'rou': '揉', 'ru': '如', 'ruan': '鲁安',
    'rui': '瑞', 'run': '伦', 'ruo': '若',
    'ya': '亚', 'yan': '彦', 'yang': '扬', 'yao': '姚', 'ye': '耶', 'yi': '伊',
    'yin': '因', 'ying': '英', 'yo': '约', 'yong': '永', 'you': '优', 'yu': '宇',
    'yuan': '元', 'yue': '约', 'yun': '云',
    'wa': '瓦', 'wai': '歪', 'wan': '万', 'wang': '王', 'wei': '威', 'wen': '文',
    'weng': '翁', 'wo': '沃', 'wu': '伍',
    'e': '厄', 'ei': '诶', 'en': '恩', 'eng': '恩', 'er': '尔', 'o': '欧', 'ou': '欧',
}

# 约定俗成的专名/高频词译法；key 为小写，自动派生首字母大写、全大写与所有格。
NAME_OVERRIDES = {
    # 常见人名
    'john': '约翰', 'mary': '玛丽', 'smith': '史密斯', 'jack': '杰克', 'alice': '爱丽丝',
    'david': '大卫', 'michael': '迈克尔', 'james': '詹姆斯', 'robert': '罗伯特',
    'william': '威廉', 'richard': '理查德', 'thomas': '托马斯', 'charles': '查尔斯',
    'daniel': '丹尼尔', 'matthew': '马修', 'anthony': '安东尼', 'mark': '马克',
    'donald': '唐纳德', 'steven': '史蒂文', 'stephen': '斯蒂芬', 'paul': '保罗',
    'andrew': '安德鲁', 'joshua': '乔舒亚', 'kenneth': '肯尼思', 'kevin': '凯文',
    'brian': '布莱恩', 'george': '乔治', 'edward': '爱德华', 'ronald': '罗纳德',
    'timothy': '蒂莫西', 'jason': '杰森', 'jeffrey': '杰弗里', 'ryan': '瑞安',
    'jacob': '雅各布', 'gary': '加里', 'nicholas': '尼古拉斯', 'eric': '埃里克',
    'jonathan': '乔纳森', 'larry': '拉里', 'justin': '贾斯汀', 'scott': '斯科特',
    'brandon': '布兰登', 'benjamin': '本杰明', 'samuel': '塞缪尔', 'raymond': '雷蒙德',
    'patrick': '帕特里克', 'alexander': '亚历山大', 'henry': '亨利', 'peter': '彼得',
    'frank': '弗兰克', 'tom': '汤姆', 'jerry': '杰瑞', 'harry': '哈利', 'bob': '鲍勃',
    'bill': '比尔', 'mike': '迈克', 'steve': '史蒂夫', 'tony': '托尼', 'joe': '乔',
    'jim': '吉姆', 'sam': '山姆', 'ben': '本', 'adam': '亚当', 'oliver': '奥利弗',
    'lucas': '卢卡斯', 'noah': '诺亚', 'liam': '利亚姆', 'ethan': '伊森', 'mason': '梅森',
    'logan': '洛根', 'elijah': '伊莱贾', 'aiden': '艾登', 'emma': '艾玛',
    'olivia': '奥利维亚', 'sophia': '索菲亚', 'isabella': '伊莎贝拉', 'mia': '米娅',
    'charlotte': '夏洛特', 'amelia': '阿米莉亚', 'harper': '哈珀', 'evelyn': '伊芙琳',
    'abigail': '阿比盖尔', 'emily': '艾米丽', 'elizabeth': '伊丽莎白', 'sofia': '索菲亚',
    'avery': '艾弗里', 'ella': '艾拉', 'madison': '麦迪逊', 'scarlett': '斯嘉丽',
    'victoria': '维多利亚', 'aria': '阿里亚', 'grace': '格蕾丝', 'chloe': '克洛伊',
    'camila': '卡米拉', 'penelope': '佩内洛普', 'riley': '莱利', 'layla': '莱拉',
    'lillian': '莉莲', 'nora': '诺拉', 'zoey': '佐伊', 'zoe': '佐伊', 'mila': '米拉',
    'aubrey': '奥布里', 'hannah': '汉娜', 'lily': '莉莉', 'addison': '艾迪生',
    'eleanor': '埃莉诺', 'natalie': '娜塔莉', 'luna': '卢娜', 'savannah': '萨凡纳',
    'brooklyn': '布鲁克林', 'leah': '利亚', 'claire': '克莱尔', 'audrey': '奥黛丽',
    'allison': '艾莉森', 'anna': '安娜', 'sarah': '莎拉', 'jane': '简', 'susan': '苏珊',
    'linda': '琳达', 'karen': '凯伦', 'nancy': '南希', 'lisa': '丽莎', 'betty': '贝蒂',
    'sandra': '桑德拉', 'donna': '唐娜', 'carol': '卡罗尔', 'ruth': '露丝',
    'sharon': '莎伦', 'laura': '劳拉', 'kimberly': '金伯利', 'deborah': '黛博拉',
    'jessica': '杰西卡', 'shirley': '雪莉', 'cynthia': '辛西娅', 'angela': '安吉拉',
    'melissa': '梅利莎', 'brenda': '布伦达', 'amy': '艾米', 'rebecca': '丽贝卡',
    'virginia': '弗吉尼亚', 'kathleen': '凯瑟琳', 'pamela': '帕梅拉', 'martha': '玛莎',
    'debra': '黛布拉', 'amanda': '阿曼达', 'stephanie': '斯蒂芬妮', 'carolyn': '卡罗琳',
    'christine': '克里斯廷', 'marie': '玛丽', 'janet': '珍妮特', 'catherine': '凯瑟琳',
    'frances': '弗朗西斯', 'ann': '安', 'joyce': '乔伊斯', 'diane': '黛安',
    'julie': '朱莉', 'heather': '希瑟', 'teresa': '特蕾莎', 'doris': '多丽丝',
    'gloria': '格洛丽亚', 'jean': '琼', 'cheryl': '谢丽尔', 'mildred': '米尔德丽德',
    'katherine': '凯瑟琳', 'joan': '琼', 'ashley': '阿什利', 'judith': '朱迪思',
    'rose': '罗斯', 'janice': '贾尼丝', 'kelly': '凯利', 'nicole': '妮可', 'judy': '朱迪',
    'christina': '克里斯蒂娜', 'kathy': '凯西', 'theresa': '特蕾莎', 'beverly': '贝弗利',
    'denise': '丹妮丝', 'tammy': '塔米', 'irene': '艾琳', 'lori': '洛丽', 'rachel': '瑞秋',
    'marilyn': '玛丽莲', 'andrea': '安德烈娅', 'kathryn': '凯瑟琳', 'louise': '路易丝',
    'sara': '萨拉', 'anne': '安妮', 'jacqueline': '杰奎琳', 'wanda': '旺达',
    'bonnie': '邦妮', 'julia': '朱莉娅', 'ruby': '鲁比', 'lois': '洛伊丝', 'tina': '蒂娜',
    'phyllis': '菲莉丝', 'norma': '诺玛', 'paula': '葆拉', 'diana': '戴安娜',
    'annie': '安妮', 'robin': '罗宾', 'peggy': '佩吉', 'crystal': '克丽丝特尔',
    'gladys': '格拉迪丝', 'rita': '丽塔', 'dawn': '唐', 'connie': '康妮',
    'florence': '弗洛伦斯', 'tracy': '特蕾西', 'edna': '埃德娜', 'tiffany': '蒂法尼',
    'carmen': '卡门', 'rosa': '罗莎', 'cindy': '辛迪', 'wendy': '温迪',
    # 常见姓氏
    'johnson': '约翰逊', 'williams': '威廉姆斯', 'brown': '布朗', 'jones': '琼斯',
    'garcia': '加西亚', 'miller': '米勒', 'davis': '戴维斯', 'rodriguez': '罗德里格斯',
    'martinez': '马丁内斯', 'hernandez': '埃尔南德斯', 'lopez': '洛佩斯',
    'gonzalez': '冈萨雷斯', 'wilson': '威尔逊', 'anderson': '安德森', 'taylor': '泰勒',
    'moore': '摩尔', 'jackson': '杰克逊', 'martin': '马丁', 'lee': '李', 'perez': '佩雷斯',
    'thompson': '汤普森', 'white': '怀特', 'harris': '哈里斯', 'sanchez': '桑切斯',
    'clark': '克拉克', 'ramirez': '拉米雷斯', 'lewis': '刘易斯', 'robinson': '罗宾逊',
    'walker': '沃克', 'young': '杨', 'allen': '艾伦', 'king': '金', 'wright': '赖特',
    'torres': '托雷斯', 'nguyen': '阮', 'hill': '希尔', 'flores': '弗洛雷斯',
    'green': '格林', 'adams': '亚当斯', 'nelson': '纳尔逊', 'baker': '贝克',
    'hall': '霍尔', 'rivera': '里维拉', 'campbell': '坎贝尔', 'mitchell': '米切尔',
    'carter': '卡特', 'roberts': '罗伯茨', 'turner': '特纳', 'phillips': '菲利普斯',
    'evans': '埃文斯', 'parker': '帕克', 'collins': '柯林斯', 'edwards': '爱德华兹',
    'stewart': '斯图尔特', 'morris': '莫里斯', 'murphy': '墨菲', 'cook': '库克',
    'rogers': '罗杰斯', 'morgan': '摩根', 'peterson': '彼得森', 'cooper': '库珀',
    'reed': '里德', 'bailey': '贝利', 'bell': '贝尔', 'gomez': '戈麦斯',
    'howard': '霍华德', 'ward': '沃德', 'cox': '考克斯', 'diaz': '迪亚兹',
    'richardson': '理查森', 'wood': '伍德', 'watson': '沃森', 'brooks': '布鲁克斯',
    'bennett': '贝内特', 'gray': '格雷', 'reyes': '雷耶斯', 'cruz': '克鲁斯',
    'hughes': '休斯', 'price': '普赖斯', 'myers': '迈尔斯', 'long': '朗',
    'foster': '福斯特', 'sanders': '桑德斯', 'ross': '罗斯', 'morales': '莫拉莱斯',
    'powell': '鲍威尔', 'sullivan': '沙利文', 'russell': '罗素', 'ortiz': '奥尔蒂斯',
    'jenkins': '詹金斯', 'gutierrez': '古铁雷斯', 'perry': '佩里', 'butler': '巴特勒',
    'barnes': '巴恩斯', 'fisher': '费舍尔', 'henderson': '亨德森', 'coleman': '科尔曼',
    'simmons': '西蒙斯', 'patterson': '帕特森', 'jordan': '乔丹', 'reynolds': '雷诺兹',
    'hamilton': '汉密尔顿', 'graham': '格雷厄姆', 'kim': '金', 'gonzales': '冈萨雷斯',
    'ramos': '拉莫斯', 'wallace': '华莱士', 'griffin': '格里芬', 'west': '韦斯特',
    'cole': '科尔', 'hayes': '海斯', 'chavez': '查韦斯', 'gibson': '吉布森',
    'bryant': '布莱恩特', 'ellis': '埃利斯', 'stevens': '史蒂文斯', 'murray': '默里',
    'ford': '福特', 'marshall': '马歇尔', 'owens': '欧文斯', 'mcdonald': '麦克唐纳',
    'harrison': '哈里森', 'ruiz': '鲁伊斯', 'kennedy': '肯尼迪', 'wells': '韦尔斯',
    'alvarez': '阿尔瓦雷斯', 'woods': '伍兹', 'mendoza': '门多萨', 'castillo': '卡斯蒂略',
    'olson': '奥尔森', 'webb': '韦布', 'washington': '华盛顿', 'tucker': '塔克',
    'freeman': '弗里曼', 'burns': '伯恩斯', 'vasquez': '巴斯克斯', 'snyder': '斯奈德',
    'simpson': '辛普森', 'crawford': '克劳福德', 'jimenez': '希门尼斯', 'porter': '波特',
    'shaw': '肖', 'gordon': '戈登', 'wagner': '瓦格纳', 'hunter': '亨特',
    'romero': '罗梅罗', 'hicks': '希克斯', 'dixon': '狄克逊', 'hunt': '亨特',
    'palmer': '帕尔默', 'robertson': '罗伯逊', 'black': '布莱克', 'holmes': '霍姆斯',
    'stone': '斯通', 'meyer': '迈耶', 'boyd': '博伊德', 'mills': '米尔斯',
    'warren': '沃伦', 'fox': '福克斯', 'rice': '赖斯', 'moreno': '莫雷诺',
    'schmidt': '施密特', 'patel': '帕特尔', 'ferguson': '弗格森', 'nichols': '尼科尔斯',
    'herrera': '埃雷拉', 'medina': '梅迪纳', 'fernandez': '费尔南德斯', 'weaver': '韦弗',
    'daniels': '丹尼尔斯', 'stephens': '斯蒂芬斯', 'gardner': '加德纳', 'payne': '佩恩',
    'kelley': '凯利', 'dunn': '邓恩', 'pierce': '皮尔斯', 'arnold': '阿诺德',
    'spencer': '斯宾塞', 'peters': '彼得斯', 'hawkins': '霍金斯', 'grant': '格兰特',
    'willis': '威利斯', 'klein': '克莱因', 'manning': '曼宁',
    # 地名 / 国家 / 语言
    'london': '伦敦', 'paris': '巴黎', 'tokyo': '东京', 'beijing': '北京',
    'shanghai': '上海', 'moscow': '莫斯科', 'berlin': '柏林', 'rome': '罗马',
    'madrid': '马德里', 'sydney': '悉尼', 'toronto': '多伦多', 'chicago': '芝加哥',
    'boston': '波士顿', 'california': '加利福尼亚', 'america': '美国',
    'american': '美国人', 'england': '英格兰', 'english': '英语', 'britain': '英国',
    'british': '英国', 'china': '中国', 'chinese': '中文', 'japan': '日本',
    'japanese': '日语', 'france': '法国', 'french': '法语', 'germany': '德国',
    'german': '德语', 'italy': '意大利', 'italian': '意大利语', 'spain': '西班牙',
    'spanish': '西班牙语', 'russia': '俄罗斯', 'russian': '俄语', 'india': '印度',
    'indian': '印度', 'australia': '澳大利亚', 'canada': '加拿大', 'mexico': '墨西哥',
    'brazil': '巴西', 'korea': '韩国', 'korean': '韩语', 'europe': '欧洲',
    'european': '欧洲', 'africa': '非洲', 'african': '非洲', 'asia': '亚洲',
    'asian': '亚洲', 'los': '洛斯', 'angeles': '安吉利斯', 'san': '圣',
    'francisco': '弗朗西斯科',
    # 月份 / 星期
    'january': '一月', 'february': '二月', 'march': '三月', 'april': '四月',
    'may': '五月', 'june': '六月', 'july': '七月', 'august': '八月',
    'september': '九月', 'october': '十月', 'november': '十一月', 'december': '十二月',
    'monday': '星期一', 'tuesday': '星期二', 'wednesday': '星期三', 'thursday': '星期四',
    'friday': '星期五', 'saturday': '星期六', 'sunday': '星期日',
    # 称谓 / 高频专名
    'mr': '先生', 'mrs': '夫人', 'ms': '女士', 'dr': '博士',
}


def load_syllable_table(lexicon_path):
    char_readings = defaultdict(set)
    reading_chars = defaultdict(set)
    with io.open(lexicon_path, encoding='utf-8') as f:
        for line in f:
            p = line.split()
            if len(p) < 3 or len(p[0]) != 1 or not ('\u4e00' <= p[0] <= '\u9fff'):
                continue
            toks = p[1:]
            d = toks.index('_') if '_' in toks else len(toks)
            grp = toks[:d]
            if grp and grp[0] == 'Ø':
                grp = grp[1:]
            if len(grp) >= 2:
                syl = ''.join(grp[:-1])
                char_readings[p[0]].add(syl)
                reading_chars[syl].add(p[0])
    return char_readings, reading_chars


def build_char_map(char_readings, reading_chars, valid):
    def rank(ch):
        try:
            b = ch.encode('gb2312')
            gb = 0 if len(b) == 2 and 0xB0 <= b[0] <= 0xD7 else 1
        except UnicodeEncodeError:
            gb = 2
        return (len(char_readings[ch]) > 1, gb, ord(ch))

    result = {}
    for syl in valid:
        if syl in SYLLABLE_OVERRIDES:
            ch = SYLLABLE_OVERRIDES[syl]
            if len(ch) == 1:
                result[syl] = ch
                continue
            result[syl] = ch
            continue
        cands = sorted(reading_chars.get(syl, ()), key=rank)
        if cands:
            result[syl] = cands[0]
    return result


def base_syllable(valid, onset_letter, final):
    if onset_letter == '':
        standalone = {
            'i': 'yi', 'u': 'wu', 'e': 'e', 'a': 'a', 'ai': 'ai', 'ao': 'ao',
            'ou': 'ou', 'ei': 'ei', 'an': 'an', 'en': 'en', 'ang': 'ang',
            'eng': 'eng', 'er': 'er', 'o': 'o',
        }
        return standalone.get(final, final)
    if onset_letter in ('j', 'q', 'x'):
        final = {
            'a': 'ia', 'ai': 'ie', 'ao': 'iao', 'an': 'ian', 'ang': 'iang',
            'e': 'ie', 'ei': 'ie', 'en': 'in', 'eng': 'ing', 'ou': 'iu',
            'u': 'u', 'i': 'i',
        }.get(final, final)
    elif onset_letter == 'w':
        final = {
            'a': 'a', 'ai': 'ai', 'ao': 'o', 'an': 'an', 'ang': 'ang',
            'e': 'o', 'ei': 'ei', 'en': 'en', 'eng': 'eng', 'i': 'ei',
            'o': 'o', 'ou': 'o', 'u': 'u',
        }.get(final, final)
    elif onset_letter == 'y':
        final = {
            'a': 'a', 'ai': 'e', 'ao': 'ao', 'an': 'an', 'ang': 'ang',
            'e': 'e', 'ei': 'e', 'en': 'an', 'eng': 'ing', 'i': 'i',
            'o': 'o', 'ou': 'ou', 'u': 'ou',
        }.get(final, final)
    if onset_letter in ('b', 'p', 'm', 'f'):
        if final == 'e' and onset_letter in ('b', 'p', 'f'):
            final = 'u'
        elif final == 'ou':
            final = 'o'
        elif onset_letter == 'f' and final in ('i', 'ai'):
            final = 'ei'
    cand = onset_letter + final
    if cand in valid:
        return cand
    if final == 'ei':
        alt = onset_letter + 'ai'
        if alt in valid:
            return alt
    if onset_letter == 'r' and cand not in valid:
        alt = 'l' + final
        if alt in valid:
            return alt
    for alt_final in ('a', 'e', 'i', 'u', 'ei', 'ai'):
        alt = onset_letter + alt_final
        if alt in valid:
            return alt
    return final if final in valid else 'e'


def vowel_final(vowel, stress, cons_phone):
    if vowel == 'AA':
        return 'a'
    if vowel == 'AE':
        return 'ai'
    if vowel in ('AO', 'AW'):
        return 'ao'
    if vowel == 'AY':
        return 'ai'
    if vowel == 'EH':
        return 'ei' if cons_phone in ('B', 'P', 'M', 'F', 'V', 'W', 'L', 'R') else 'ai'
    if vowel == 'ER':
        return 'er'
    if vowel == 'EY':
        return 'ei'
    if vowel in ('IH', 'IY'):
        return 'i'
    if vowel == 'OW':
        return 'ou'
    if vowel == 'OY':
        return 'ao'
    if vowel in ('UH', 'UW'):
        return 'u'
    if vowel == 'AH':
        if stress in ('1', '2'):
            return 'a'
        if cons_phone in ('B', 'P', 'F'):
            return 'u'
        if cons_phone == 'M':
            return 'a'
        return 'e'
    return 'e'


def onset_letter_for(cons, vowel):
    letter = CONS_LETTER.get(cons, '')
    if cons in ('S', 'TH') and vowel in ('IH', 'IY'):
        letter = 'x'
    elif cons in ('G', 'K', 'HH') and vowel in ('IH', 'IY'):
        letter = {'G': 'j', 'K': 'q', 'HH': 'x'}[cons]
    return letter


class Transliterator:
    def __init__(self, valid, char_map, used_syllables):
        self.valid = valid
        self.char_map = char_map
        self.used = used_syllables

    def render_syllable(self, onset, vowel_phone, coda):
        vowel = vowel_phone.rstrip('012')
        stress = vowel_phone[len(vowel):] or ''
        cons = onset[-1] if onset else ''
        letter = ''
        prefix = ''
        if len(onset) > 1:
            prefix = ''.join(STANDALONE.get(c, '') for c in onset[:-1])
            cons = onset[-1]
        if cons:
            if cons == 'NG':
                prefix += STANDALONE['NG']
                letter = ''
                cons = ''
            else:
                letter = onset_letter_for(cons, vowel)

        out = []
        if vowel == 'OY':
            ao = self.base(letter, 'ao')
            if ao not in self.valid:
                ao = self.base(letter, 'o')
            if ao in self.valid:
                out.append(ao)
            out.append('yi')
        elif vowel == 'ER':
            if letter:
                out.append(self.base(letter, 'e'))
            out.append('er')
        elif cons == 'R' and vowel in ('AA', 'AO', 'OW'):
            out.append('luo')
        elif cons == 'JH' and vowel == 'OW':
            out.append('qiao')
        else:
            final = vowel_final(vowel, stress, cons)
            if vowel == 'AH' and letter == '' and stress not in ('1', '2'):
                final = 'e'
            if vowel == 'AH' and letter == 'm' and stress == '0':
                final = 'e'
            if vowel == 'EH' and letter == '':
                final = 'ai'
            if vowel == 'EY' and letter == 'g':
                final = 'ai'
            if vowel == 'OW':
                special = {
                    'n': 'nuo', 's': 'suo', 'z': 'zuo', 't': 'tuo', 'd': 'duo',
                }.get(letter)
                if special:
                    out.append(special)
                else:
                    out.append(self.base(letter, final))
            else:
                out.append(self.base(letter, final))

        for c in coda:
            if c in ('N', 'NG'):
                suffix = 'n' if c == 'N' else 'ng'
                last = out[-1] if out else ''
                if vowel == 'AE' and last.endswith('ai'):
                    converted = last[:-2] + ('an' if c == 'N' else 'ang')
                    if converted in self.valid:
                        out[-1] = converted
                        continue
                if last.endswith('ao'):
                    converted = last[:-2] + 'ang'
                    if converted in self.valid:
                        out[-1] = converted
                        continue
                if c == 'NG' and last.endswith('ai'):
                    converted = last[:-2] + 'ang'
                    if converted in self.valid:
                        out[-1] = converted
                        continue
                if c == 'N' and vowel in ('UW', 'UH'):
                    out.append('en')
                    continue
                cand = last + suffix
                if cand in self.valid:
                    out[-1] = cand
                else:
                    out.append('en')
            elif c == 'M':
                out.append('m')
            elif c in ('L', 'R'):
                if out and out[-1] == 'er':
                    continue
                out.append('er')
            else:
                out.append(STANDALONE.get(c, ''))
        self.used.update(s for s in out if s.isascii())
        return prefix + ''.join(self.char_map.get(s, s) for s in out)

    def base(self, letter, final):
        return base_syllable(self.valid, letter, final)

    def syllabify(self, phones):
        vidx = [i for i, p in enumerate(phones) if p.rstrip('012') in ARPABET_VOWELS]
        if not vidx:
            return []
        groups = []
        prev_end = 0
        for k, vi in enumerate(vidx):
            if k == 0:
                groups.append([phones[:vi], phones[vi], []])
            else:
                between = phones[prev_end:vi]
                if between:
                    if between[-1] == 'NG':
                        onset = []
                        coda = between
                    else:
                        onset = [between[-1]]
                        coda = between[:-1]
                    groups[-1][2].extend(coda)
                    groups.append([onset, phones[vi], []])
                else:
                    groups.append([[], phones[vi], []])
            prev_end = vi + 1
        groups[-1][2].extend(phones[prev_end:])
        return groups

    def read_phones(self, phones):
        out = []
        for onset, vowel, coda in self.syllabify(phones):
            rendered = self.render_syllable(onset, vowel, coda)
            if rendered:
                out.append(rendered)
        return ''.join(out)


def parse_cmudict(path):
    entries = {}
    with io.open(path, encoding='utf-8') as f:
        for line in f:
            line = line.split('#', 1)[0].strip()
            if not line:
                continue
            parts = line.split()
            word = parts[0]
            if '(' in word:
                continue
            entries[word] = parts[1:]
    return entries


def generate(cmu_path, lexicon_path, output_path, validate_paths):
    char_readings, reading_chars = load_syllable_table(lexicon_path)
    cmu = parse_cmudict(cmu_path)
    valid = set(reading_chars.keys())
    used = set()
    # Two-pass: first discover syllables, then build char map with all valid fallbacks.
    dummy_chars = build_char_map(char_readings, reading_chars, valid)
    for s in SYLLABLE_OVERRIDES:
        valid.add(s)
        dummy_chars.setdefault(s, SYLLABLE_OVERRIDES[s])
    # Ensure every syllable the rules can emit has a char.
    for syl in sorted(valid):
        if syl not in dummy_chars and reading_chars.get(syl):
            dummy_chars[syl] = build_char_map(char_readings, reading_chars, [syl])[syl]
    translit = Transliterator(valid, dummy_chars, used)
    words = {}
    for word, phones in cmu.items():
        if not re.fullmatch(r"[a-z][a-z'-]*[a-z]", word):
            continue
        reading = translit.read_phones(phones)
        if reading:
            words[word] = reading

    # Include any newly encountered syllables in char map check.
    missing = sorted(s for s in used if s not in dummy_chars)
    if missing:
        raise SystemExit('Unable to map syllables: %s' % missing)
    for s, ch in SYLLABLE_OVERRIDES.items():
        if len(ch) != 1:
            continue
        if s in char_readings and s not in char_readings[ch]:
            # 人工 override 允许近似音，但要求字确实在 lexicon 中。
            pass

    # Overrides: lowercase, Titlecase, UPPERCASE, and possessive forms.
    for key, reading in NAME_OVERRIDES.items():
        words[key] = reading
        words[key.capitalize()] = reading
        words[key.upper()] = reading
        words[key + "'s"] = reading + '兹'
        words[key.capitalize() + "'s"] = reading + '兹'
        words[key.upper() + "'S"] = reading + '兹'

    # Validate every output character is covered by every target lexicon.
    for path in validate_paths:
        path = Path(path)
        if not path.is_file():
            continue
        allowed = set()
        with io.open(path, encoding='utf-8-sig', errors='ignore') as f:
            for line in f:
                parts = line.split()
                if parts and len(parts[0]) == 1 and '\u4e00' <= parts[0] <= '\u9fff':
                    allowed.add(parts[0])
        if not allowed:
            continue
        bad = {}
        for w, r in words.items():
            for ch in r:
                if '\u4e00' <= ch <= '\u9fff' and ch not in allowed:
                    bad.setdefault(ch, w)
        if bad:
            raise SystemExit('Characters missing from %s: %s' % (path, bad))

    keys = sorted(words.keys(), key=lambda x: (x.lower(), x))
    output_path = Path(output_path)
    output_path.parent.mkdir(parents=True, exist_ok=True)
    with io.open(output_path, 'w', encoding='utf-8', newline='\n') as f:
        for k in keys:
            f.write('%s\t%s\n' % (k, words[k]))
    return len(words), output_path.stat().st_size, len(used)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--cmu', required=True)
    parser.add_argument('--lexicon', required=True)
    parser.add_argument('--out', required=True)
    parser.add_argument('--validate', action='append', default=[])
    args = parser.parse_args()
    n, size, used = generate(args.cmu, args.lexicon, args.out, args.validate)
    print('entries=%d bytes=%d used_syllables=%d' % (n, size, used))


if __name__ == '__main__':
    main()
```
