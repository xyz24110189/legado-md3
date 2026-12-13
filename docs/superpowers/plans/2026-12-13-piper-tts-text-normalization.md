# Piper 中文 TTS 文本归一化与多音字修复方案

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在不改模型、不改 native 代码、不改 `piper` 资产的前提下，修复内置 Piper 朗读对电话、日期、时间、百分比、单位、货币、分数、版本号、范围、常见姓氏多音字及 Baker `行长` 的错误读法。

**Architecture:** 在 Kotlin 侧新增纯函数 `PiperTextNormalizer`，在文本送进 `sherpa-onnx` 之前做确定性归一化；同时修正 `PiperEngine` 的 FST 顺序，并把 VITS 的 `lexicon/dataDir` 选择从错误的目录探测改成基于 `lexicon.txt` 是否存在的显式分支。中文数字最终仍由模型自带 FST 完成，因此单测断言的是 FST 之前的中间结果。

**Tech Stack:** Kotlin 2.x / AGP 9.2.1 / sherpa-onnx 1.13.8 AAR / JUnit4 / Piper VITS + Matcha 中文模型。

**提交策略:** 仓库约定「未明确要求不自动提交」。本计划中的 commit 步骤默认跳过，仅在用户明确要求时执行。

---

## 一、已确认的结论

### 1. 模型与前端

- 模型映射在 `PiperModelManager.kt`：
  - `chaowen` → `VITS_ESPEAK`
  - `baker` → `MATCHA`
  - `xiao_ya` 已按后续决策移除。
- ONNX metadata：
  - 超雯：`model_type=vits`、`comment=piper`、`language=Chinese`、`voice=zh`、`has_espeak=0`、`has_g2pw=1`、`sample_rate=22050`。
  - Baker：`model_type=matcha-tts`、`language=Chinese`、`has_espeak=0`、`jieba=1`、`use_eos_bos=0`、`sample_rate=22050`，无 `is_zh_en`。
- 应用内 sherpa-onnx 1.13.8 前端选择：
  - VITS：`meta_data.jieba || meta_data.use_g2pw` → `CharacterLexicon`。
  - Matcha：`meta_data.jieba` → `CharacterLexicon`。
- 因此两个模型实际都走词典前端，不跑运行时 g2pW，也没有英文 espeak 回退。

### 2. `CharacterLexicon` 行为

- 从左到右贪心最长匹配，最多 10 个码点。
- 命中词条 → 使用词级拼音。
- 未命中 → 逐字查单字词条。
- 仍查不到 → `Ignore OOV`，静默丢弃。
- `use_g2pw` 只控制 BOS/EOS，不参与普通文本注音。
- 所以 OOV 的符号和英文不会报错，只会被丢掉或留下不可读片段。

### 3. 已复现的问题

- 电话：
  - 当前 `ruleFsts` 实际按字母序生成 `date.fst, number.fst, phone.fst`。
  - `number.fst` 先把手机号转成中文基数，`phone.fst` 永远匹配不到。
  - `13800138000` 当前读成「一百三十八亿零一十三万八千」。
  - 带分隔符的 `138-0013-8000`、`010-12345678` 即使调整 FST 顺序仍无法可靠处理。
- 日期 / 时间：
  - `2024-12-12` → `二千零二十四-十二-十二`。
  - `12:30` → `十二:三十`。
  - `3:05` → `三:零五`。
- 百分比 / 单位 / 货币：
  - `50%` → `五十%`，`%` 被 OOV。
  - `10℃` → `十℃`。
  - `5km` → `五km`。
  - `3kg` → `三kg`。
  - `$5` 的 `$` 命中 EOS token，读法异常。
- 分数 / 范围 / 版本：
  - `1/2` → `一/二`，`/` OOV。
  - `1-2` → `一-二`。
  - `1.2.3` → `一.二点三`。
- 多音字：
  - 小雅 / 超雯词典有 `行长`，读法正确。
  - Baker 词典缺 `行长`，读成 `xing2 zhang3`。
  - 三模型姓氏多音字均失败：`解缙`→jiě、`仇英`→chóu、`区楚良`→qū、`查良镛`→chá、`朴树`→pǔ。
- 英文：
  - `Hello`、`A` 被 OOV 丢弃。
  - 当前三模型无英文前端，代码层没有可靠通用修复。

### 4. 关键词典事实

- 小雅 / 超雯词典：
  - `行长 h ang 2 _ zh ang 3 _`
  - 单字 `长` = `ch ang 2`（cháng）
  - 有 `单于 ch an 2 _ y u 2 _`
  - 有 `尉迟 y u 4 _ ch i 2 _`
  - 有 `万俟 m o 4 _ q i 2 _`
- Baker 词典：
  - `银行 yin2 hang2`
  - 单字 `长` = `zhang3`
  - **缺 `行长`**
- 已验证替换用同音字在词典中存在：
  - `谢`=xie4、`求`=qiu2、`欧`=ou1、`渣`=zha1、`瓢`=piao2、`善`=shan4、`航`=hang2。
  - Baker 单字 `长`=zhang3，因此 `航长` → `hang2 zhang3`。

### 5. 关键决策

- **词条直接写进模型词典。** 修改 tarball 内的 `baker/lexicon.txt` 与 `chaowen/lexicon.txt`，不再使用构建时覆盖 hook。
- **重新打包并上传新资产。** 新资产为 `piper-assets-v2.tar.gz`，同时移除 `xiao_ya`，并更新 CI 的 URL 与 SHA256。
- **移除小雅模型。** `PiperModelManager.MODELS` 只保留超雯与 Baker。
- **姓氏用完整词条。** 不全局替换单字 `解/仇/区/查/朴`，由 `CharacterLexicon` 按完整姓名匹配。
- **不总是同时传 `lexicon` 和 `dataDir`。** 保留原分支语义，避免 `data_dir` 非空影响 `add_blank` 判断。
- **英文不修。** 需要多语言模型或外接 TTS，本计划明确不做。
- **归一化放在 `PiperEngine` 内。** 覆盖 `synthesize` 与 `synthesizeWithCallback` 全部入口。

### 6. 实施范围

- Create:
  - `app/src/main/java/io/legado/app/help/readaloud/playback/PiperTextNormalizer.kt`
  - `app/src/test/java/io/legado/app/help/readaloud/playback/PiperTextNormalizerTest.kt`
- Modify:
  - `app/src/main/java/io/legado/app/help/readaloud/playback/PiperEngine.kt`
  - `app/src/main/java/io/legado/app/help/readaloud/playback/PiperModelManager.kt`
  - `.github/workflows/release.yml`
  - 外部资产：`piper-assets-v2.tar.gz`
- Delete:
  - `app/src/main/assets/piper/xiao_ya/**`（本地解压副本）
  - `piper-lexicon-overrides/**`（不再使用构建 hook）
- 不改：
  - `sherpa-onnx` native 代码

---

## 二、文件结构

- `PiperTextNormalizer.kt`
  - 纯 Kotlin、无 Android 依赖、可 JVM 单测。
  - 负责全角转半角、电话、日期、时间、百分比、分数、货币、单位、范围、版本号；姓名多音字交给模型词典，不再做同音替换。
- `PiperTextNormalizerTest.kt`
  - 断言 FST 之前的中间字符串。
  - 不加载模型、不依赖 Android。
- `PiperEngine.kt`
  - `modelKey` 变为 `private val`，用于加载资产；归一化不再依赖它。
  - 修正 `ruleFsts` 顺序。
  - `VITS_ESPEAK` 分支改为 `hasLexicon` 显式判断。
  - `synthesize` / `synthesizeWithCallback` 调用归一化。

---

## 三、执行任务

### Task 1: 写失败测试

**Files:**
- Test: `app/src/test/java/io/legado/app/help/readaloud/playback/PiperTextNormalizerTest.kt`

- [x] **Step 1: 创建测试文件**

写入以下完整内容：

```kotlin
package io.legado.app.help.readaloud.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class PiperTextNormalizerTest {

    @Test
    fun phoneNumbersAreNormalizedBeforeFst() {
        assertEquals("电话幺三八零零幺三八零零零", normalize("电话13800138000"))
        assertEquals("幺三八零零幺三八零零零", normalize("138-0013-8000"))
        assertEquals("零幺零幺二三四五六七八", normalize("010-12345678"))
        assertEquals("四零零幺二三四五六七", normalize("400-123-4567"))
    }

    @Test
    fun datesAndTimesAreNormalizedBeforeFst() {
        assertEquals("2024年12月12日", normalize("2024-12-12"))
        assertEquals("2024年12月12日", normalize("2024/12/12"))
        assertEquals("2024年12月12日", normalize("2024.12.12"))
        assertEquals("12点30分", normalize("12:30"))
        assertEquals("3点05分", normalize("3:05"))
    }

    @Test
    fun percentUnitsCurrencyAndFractionsAreNormalized() {
        assertEquals("百分之50", normalize("50%"))
        assertEquals("百分之50", normalize("50％"))
        assertEquals("百分之3.5", normalize("3.5%"))
        assertEquals("10摄氏度", normalize("10℃"))
        assertEquals("10摄氏度", normalize("10°C"))
        assertEquals("5公里", normalize("5km"))
        assertEquals("3公斤", normalize("3kg"))
        assertEquals("5美元", normalize("\$5"))
        assertEquals("2分之1", normalize("1/2"))
        assertEquals("1到2", normalize("1-2"))
        assertEquals("1点2点3", normalize("1.2.3"))
    }

    @Test
    fun existingFstInputsAreLeftAlone() {
        assertEquals("2024年12月12日", normalize("2024年12月12日"))
        assertEquals("3.5万元", normalize("3.5万元"))
        assertEquals("负5度", normalize("负5度"))
        assertEquals("第3章", normalize("第3章"))
        assertEquals("百分之五十", normalize("百分之五十"))
        assertEquals("1.2", normalize("1.2"))
    }

    @Test
    fun polyphoneNamesAreLeftForLexicon() {
        assertEquals("解缙", normalize("解缙"))
        assertEquals("仇英", normalize("仇英"))
        assertEquals("区楚良", normalize("区楚良"))
        assertEquals("查良镛", normalize("查良镛"))
        assertEquals("朴树", normalize("朴树"))
        assertEquals("单田芳", normalize("单田芳"))
        assertEquals("银行行长", normalize("银行行长"))
    }

    private fun normalize(text: String) = PiperTextNormalizer.normalize(text)
}
```

- [x] **Step 2: 运行测试，确认 RED**

```powershell
$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'
.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.PiperTextNormalizerTest"
```

预期失败原因：

```text
Unresolved reference: PiperTextNormalizer
```

不要继续到 Task 2，直到确认失败原因是类不存在。

---

### Task 2: 实现 `PiperTextNormalizer`

**Files:**
- Create: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperTextNormalizer.kt`

- [x] **Step 1: 创建实现文件**

写入以下完整内容：

```kotlin
package io.legado.app.help.readaloud.playback

import java.util.Locale

object PiperTextNormalizer {

    private val HALF_WIDTH = mapOf(
        '０' to '0', '１' to '1', '２' to '2', '３' to '3', '４' to '4',
        '５' to '5', '６' to '6', '７' to '7', '８' to '8', '９' to '9',
        '＄' to '$', '．' to '.', '％' to '%', '＋' to '+', '－' to '-',
        '／' to '/', '：' to ':',
    )

    private val DIGITS = charArrayOf('零', '幺', '二', '三', '四', '五', '六', '七', '八', '九')

    private val SERVICE_PHONE = Regex(
        """(?<![0-9])([48]00)[-\s]?([0-9]{3})[-\s]?([0-9]{4})(?![0-9])"""
    )
    private val MOBILE_PHONE = Regex(
        """(?<![0-9])(?:\+?86[-\s]?)?(1[3-9][0-9])[-\s]?([0-9]{4})[-\s]?([0-9]{4})(?![0-9])"""
    )
    private val LANDLINE_PHONE = Regex(
        """(?<![0-9])(0[0-9]{2,3})[-\s]?([0-9]{7,8})(?![0-9])"""
    )

    private val DATE_YMD = Regex(
        """(?<![0-9])([0-9]{4})[./-]([0-9]{1,2})[./-]([0-9]{1,2})(?![0-9])"""
    )
    private val DATE_YM = Regex(
        """(?<![0-9])([0-9]{4})[./-]([0-9]{1,2})(?![0-9])"""
    )
    private val TIME = Regex(
        """(?<![0-9])([0-9]{1,2}):([0-9]{2})(?::([0-9]{2}))?(?![0-9])"""
    )
    private val PERCENT = Regex(
        """(?<!百分之)([0-9]+(?:\.[0-9]+)?)\s*%"""
    )
    private val FRACTION = Regex(
        """(?<![0-9])([0-9]+)/([0-9]+)(?![0-9])"""
    )
    private val RANGE = Regex(
        """(?<![0-9])([0-9]+(?:\.[0-9]+)?)\s*[-~～至—]\s*([0-9]+(?:\.[0-9]+)?)(?![0-9])"""
    )

    private val UNIT = Regex(
        """(?i)(?<![A-Za-z])([0-9]+(?:\.[0-9]+)?)\s*(km/h|m/s|kwh|khz|mhz|ghz|km|kg|mg|cm|mm|ml|kw|kva|m2|m²|m3|m³|l|m|℃|°c|℉|°f)(?![A-Za-z])"""
    )
    private val UNIT_NAMES = mapOf(
        "km/h" to "公里每小时",
        "m/s" to "米每秒",
        "kwh" to "千瓦时",
        "khz" to "千赫兹",
        "mhz" to "兆赫兹",
        "ghz" to "吉赫兹",
        "km" to "公里",
        "kg" to "公斤",
        "mg" to "毫克",
        "cm" to "厘米",
        "mm" to "毫米",
        "ml" to "毫升",
        "kw" to "千瓦",
        "kva" to "千伏安",
        "m2" to "平方米",
        "m²" to "平方米",
        "m3" to "立方米",
        "m³" to "立方米",
        "l" to "升",
        "m" to "米",
        "℃" to "摄氏度",
        "°c" to "摄氏度",
        "℉" to "华氏度",
        "°f" to "华氏度",
    )

    private val CURRENCY = Regex(
        """([${'$'}¥￥€£])\s*([0-9]+(?:\.[0-9]+)?)"""
    )
    private val CURRENCY_NAMES = mapOf(
        "\$" to "美元",
        "¥" to "元",
        "￥" to "元",
        "€" to "欧元",
        "£" to "英镑",
    )

    private val VERSION = Regex(
        """(?<![0-9.])([0-9]+(?:\.[0-9]+){2,})(?![0-9.])"""
    )

    fun normalize(text: String): String {
        if (text.isEmpty()) return text

        var s = toHalfWidth(text)

        s = SERVICE_PHONE.replace(s) { m ->
            phoneDigits(m.groupValues[1] + m.groupValues[2] + m.groupValues[3])
        }
        s = MOBILE_PHONE.replace(s) { m ->
            phoneDigits(m.groupValues[1] + m.groupValues[2] + m.groupValues[3])
        }
        s = LANDLINE_PHONE.replace(s) { m ->
            phoneDigits(m.groupValues[1] + m.groupValues[2])
        }

        s = DATE_YMD.replace(s) { m ->
            "${m.groupValues[1]}年${m.groupValues[2]}月${m.groupValues[3]}日"
        }
        s = DATE_YM.replace(s) { m ->
            "${m.groupValues[1]}年${m.groupValues[2]}月"
        }

        s = TIME.replace(s) { m ->
            val hour = m.groupValues[1]
            val minute = m.groupValues[2]
            val second = m.groupValues[3]
            when {
                second.isNotEmpty() && second != "00" -> "${hour}点${minute}分${second}秒"
                minute == "00" -> "${hour}点整"
                else -> "${hour}点${minute}分"
            }
        }

        s = PERCENT.replace(s) { m -> "百分之${m.groupValues[1]}" }

        s = FRACTION.replace(s) { m ->
            "${m.groupValues[2]}分之${m.groupValues[1]}"
        }

        s = CURRENCY.replace(s) { m ->
            val unit = CURRENCY_NAMES[m.groupValues[1]] ?: m.groupValues[1]
            "${m.groupValues[2]}$unit"
        }

        s = UNIT.replace(s) { m ->
            val unit = m.groupValues[2].lowercase(Locale.ROOT)
            "${m.groupValues[1]}${UNIT_NAMES[unit] ?: m.groupValues[2]}"
        }

        s = RANGE.replace(s) { m ->
            "${m.groupValues[1]}到${m.groupValues[2]}"
        }

        s = VERSION.replace(s) { m ->
            m.groupValues[1].replace('.', '点')
        }

        return s
    }

    private fun toHalfWidth(text: String): String = buildString(text.length) {
        for (c in text) append(HALF_WIDTH[c] ?: c)
    }

    private fun phoneDigits(text: String): String = buildString(text.length) {
        for (c in text) {
            if (c in '0'..'9') append(DIGITS[c - '0'])
        }
    }
}
```

- [x] **Step 2: 运行测试，确认 GREEN**

```powershell
$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'
.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.PiperTextNormalizerTest"
```

预期：全部通过。

---

### Task 3: 接入 `PiperEngine`

**Files:**
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperEngine.kt`

- [x] **Step 1: 让 `modelKey` 成为属性**

把：

```kotlin
class PiperEngine(context: Context, modelKey: String) {
```

改为：

```kotlin
class PiperEngine(context: Context, private val modelKey: String) {
```

- [x] **Step 2: 修正 FST 顺序**

把：

```kotlin
        val ruleFsts = assetNames
            .filter { it.endsWith(".fst", ignoreCase = true) }
            .sorted()
            .joinToString(",") { "$assetModelDir/$it" }
```

替换为：

```kotlin
        val ruleFsts = listOf("date.fst", "phone.fst", "number.fst")
            .mapNotNull { name ->
                assetNames.firstOrNull { it.equals(name, ignoreCase = true) }
            }
            .joinToString(",") { "$assetModelDir/$it" }
```

- [x] **Step 3: 用 `hasLexicon` 取代 `isVitsZhHf`**

把：

```kotlin
            PiperModelManager.ModelKind.VITS_ESPEAK -> {
                val onnxPath = "$assetModelDir/$onnxName"
                val dictPath = "$assetModelDir/dict"
                // vits-zh-hf 需要 lexicon + dictDir；普通 piper（超雯）使用 espeak-ng-data。
                val isVitsZhHf = assetManager.list(dictPath) != null
                AppLog.put("PiperEngine preflight kind=vits onnx=$onnxPath isVitsZhHf=$isVitsZhHf ruleFsts=$ruleFsts")
                val vits = if (isVitsZhHf) {
                    OfflineTtsVitsModelConfig(
                        model = onnxPath,
                        tokens = tokensPath,
                        lexicon = lexiconPath,
                        dictDir = dictPath,
                    )
                } else {
                    OfflineTtsVitsModelConfig(
                        model = onnxPath,
                        tokens = tokensPath,
                        dataDir = espeakPath,
                    )
                }
                val factory = { provider: String ->
                    OfflineTtsModelConfig(vits = vits, numThreads = numThreads, debug = false, provider = provider)
                }
                factory
            }
```

替换为：

```kotlin
            PiperModelManager.ModelKind.VITS_ESPEAK -> {
                val onnxPath = "$assetModelDir/$onnxName"
                val dictPath = "$assetModelDir/dict"
                val hasLexicon = assetNames.any { it.equals("lexicon.txt", ignoreCase = true) }
                AppLog.put("PiperEngine preflight kind=vits onnx=$onnxPath hasLexicon=$hasLexicon ruleFsts=$ruleFsts")
                val vits = if (hasLexicon) {
                    OfflineTtsVitsModelConfig(
                        model = onnxPath,
                        tokens = tokensPath,
                        lexicon = lexiconPath,
                        dictDir = dictPath,
                    )
                } else {
                    OfflineTtsVitsModelConfig(
                        model = onnxPath,
                        tokens = tokensPath,
                        dataDir = espeakPath,
                    )
                }
                val factory = { provider: String ->
                    OfflineTtsModelConfig(vits = vits, numThreads = numThreads, debug = false, provider = provider)
                }
                factory
            }
```

- [x] **Step 4: 在 `synthesize` 前归一化**

把：

```kotlin
    fun synthesize(text: String, speed: Float): FloatArray = runCatching {
        val audio: GeneratedAudio = tts.generate(
            text = text,
            sid = 0,
            speed = speed.coerceIn(0.5f, 2.0f),
        )
        audio.samples
    }.getOrElse {
```

改为：

```kotlin
    fun synthesize(text: String, speed: Float): FloatArray = runCatching {
        val normalizedText = PiperTextNormalizer.normalize(text)
        val audio: GeneratedAudio = tts.generate(
            text = normalizedText,
            sid = 0,
            speed = speed.coerceIn(0.5f, 2.0f),
        )
        audio.samples
    }.getOrElse {
```

- [x] **Step 5: 在 `synthesizeWithCallback` 前归一化**

把：

```kotlin
    ): FloatArray = runCatching {
        tts.generateWithCallback(
            text, 0, speed.coerceIn(0.5f, 2.0f), onChunk,
        ).samples
    }.getOrElse {
```

改为：

```kotlin
    ): FloatArray = runCatching {
        val normalizedText = PiperTextNormalizer.normalize(text)
        tts.generateWithCallback(
            normalizedText, 0, speed.coerceIn(0.5f, 2.0f), onChunk,
        ).samples
    }.getOrElse {
```

---

### Task 4: 编译与测试

**Files:**
- Test: `app/src/test/java/io/legado/app/help/readaloud/playback/PiperTextNormalizerTest.kt`
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperEngine.kt`

- [x] **Step 1: 运行目标单测**

```powershell
$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'
.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.PiperTextNormalizerTest"
```

预期：BUILD SUCCESSFUL，测试全部通过。

- [x] **Step 2: 编译 Kotlin**

```powershell
$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'
.\gradlew.bat :app:compileAppDebugKotlin
```

预期：BUILD SUCCESSFUL。

- [x] **Step 3: 可选跑完整 JVM 单测**

```powershell
$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'
.\gradlew.bat test
```

预期：BUILD SUCCESSFUL。

---

## 四、真机验收

用任意一个模型朗读：

```text
电话138-0013-8000，2024-12-12 12:30，气温10℃，速度5km，增长50%，价格$5，比例1/2，范围1-2。解缙、仇英、区楚良、查良镛、朴树。
```

预期：

- 电话：幺三八零零幺三八零零零
- 日期：二零二四年十二月十二日
- 时间：十二点三十分
- 温度：十摄氏度
- 速度：五公里
- 百分比：百分之五十
- 价格：五美元
- 比例：二分之一
- 范围：一到二
- 姓名：解缙、仇英、区楚良、查良镛、朴树、单田芳

Baker 额外验证：

```text
银行行长
```

预期读成 `yín háng háng zhǎng`，而不是 `xíng zhǎng`；由 Baker 词典新增的 `行长 hang2 zhang3` 词条保证。

---

## 五、风险与约束

- **不要无条件同时传 `lexicon` 和 `dataDir`。** 原生 VITS 实现中 `data_dir` 非空会影响 `add_blank` 判断；必须保持 `hasLexicon` 二选一分支。
- **不要把 `ruleFsts` 改回 `.sorted()`。** 字母序会让 `number.fst` 抢在 `phone.fst` 前执行。
- **不要全局替换姓氏单字。** 只补完整姓名词条，避免误伤普通词。
- **电话正则会匹配 11 位手机号、0 开头座机、400/800 号码。** 普通长数字串可能被当作电话逐位读；这是有意取舍，优先保证电话可读。
- **英文 / 拉丁字母仍不支持。** 当前模型没有英文前端，`Hello`、`A` 会被 OOV 丢弃；本计划不修。
- **`2024` 单独出现仍可能按基数读。** 只有完整年月日会转成 `2024年...`；裸年份的语境判断不在本计划范围。
- **`1.2` 保持小数。** 只有三段及以上版本号（如 `1.2.3`）才转成“点”分隔读法。
- **新资产必须与 workflow SHA 一致。** 上传 `piper-assets-v2.tar.gz` 后必须确认 SHA256 与 `.github/workflows/release.yml` 相同，否则 release 会在校验步骤失败。
- **词条必须与 `tokens.txt` 匹配。** 新增拼音前先确认对应 token 存在，否则 `CharacterLexicon` 会忽略该词条。

---

## 六、验收清单

- [x] `PiperTextNormalizerTest` 先 RED 后 GREEN。
- [x] `:app:compileAppDebugKotlin` 通过。
- [x] `PiperEngine.kt` 的 FST 顺序为 `date.fst, phone.fst, number.fst`。
- [x] `PiperEngine.kt` 不再使用 `assetManager.list(dictPath) != null` 判断 VITS 分支。
- [x] `synthesize` 和 `synthesizeWithCallback` 都经过 `PiperTextNormalizer`。
- [x] 未修改 `app/src/main/assets/piper/**`。
- [x] 未修改 `.github/workflows/release.yml`。
- [ ] 真机验收文本读法符合预期。

---

## 七、执行记录（2026-12-13）

- 已创建 `PiperTextNormalizerTest.kt` 并先运行，确认 RED：
  - 失败原因为 `Unresolved reference: PiperTextNormalizer`。
- 已实现 `PiperTextNormalizer.kt`。
- 已修改 `PiperEngine.kt`：
  - `modelKey` 改为 `private val`，用于加载资产；归一化不再依赖它。
  - FST 顺序改为 `date.fst, phone.fst, number.fst`。
  - VITS 分支改为基于 `lexicon.txt` 是否存在的 `hasLexicon` 判断。
  - `synthesize` / `synthesizeWithCallback` 接入 `PiperTextNormalizer`。
- 目标单测：
  - `.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.PiperTextNormalizerTest"`
  - 结果：`BUILD SUCCESSFUL`。
- 编译：
  - `.\gradlew.bat :app:compileAppDebugKotlin`
  - 结果：`BUILD SUCCESSFUL`。
- 全量 JVM 单测：
  - `.\gradlew.bat test`
  - 结果：`BUILD SUCCESSFUL`。
- 尚未执行：真机听感验收。

---

## 八、P0 后续优化（2026-12-13）

### 范围

只做三类低风险增强：

- 裸年份上下文。
- 更多单位与数学符号。
- 不支持字符过滤与日志。

英文混合、通用多音字、模型替换暂缓。

### 规则

- 裸年份：
  - `公元2024`、`公元前2024`、`他生于1998`、`他卒于1998` → 追加“年”。
  - `2020年代`、`2024年初`、`2024年底`、`2024年末`、`2024年前`、`2024年后` → 年份逐位转中文。
  - 裸 `2024` 不改；完整 `2024年` 不改。
- 新增单位：
  - 存储：`GB`、`MB`、`TB`、`KB`
  - 电学/物理：`V`、`A`、`W`、`N`、`J`、`Pa`、`kPa`、`MPa`、`Ω`、`Hz`
  - 化学：`mol`、`mmol`
  - 其他：`dB`、`rpm`、`fps`、`dpi`、`ppi`、`ha`、`kcal`、`cal`、`mAh`、`Ah`、`Wh`
- 新增数学符号：
  - `×`、`÷`、`=`、`≈`、`≥`、`≤`、`≠`、`±`、`√`、`∞`、`°`
  - 数字区间仍优先按“到”处理。
  - 负数 `-5` → `负5`；`1+1` → `1加1`。
- OOV 过滤：
  - 保留汉字、ASCII 字母/数字、空白、常用中英文标点。
  - 移除 emoji、装饰符号、罕见符号。
  - `PiperEngine` 记录被移除字符，最多 50 个字符。

### 文件

- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperTextNormalizer.kt`
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperEngine.kt`
- Modify: `app/src/test/java/io/legado/app/help/readaloud/playback/PiperTextNormalizerTest.kt`

### 验证

- 新增测试：
  - `bareYearsUseContextOnly`
  - `additionalUnitsAreNormalized`
  - `mathSymbolsAreNormalized`
  - `unsupportedSymbolsAreRemovedAndReported`
- 已确认 RED：
  - `Unresolved reference: sanitize`
  - `公元前2024` 未转年份。
- 已确认 GREEN：
  - `.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.PiperTextNormalizerTest"`
  - 结果：`BUILD SUCCESSFUL`。
- 编译：
  - `.\gradlew.bat :app:compileAppDebugKotlin`
  - 结果：`BUILD SUCCESSFUL`。
- 全量 JVM 单测：
  - `.\gradlew.bat test`
  - 结果：`BUILD SUCCESSFUL`。
- 待执行：真机听感验收。

### 后续方向（暂缓）

- 英文混合：优先评估支持中英混合的模型；外围分段 + 系统 TTS 只作为过渡。
- 通用多音字：优先模型词典补词或完整 G2P；同音字映射只适合高频专名。

---

## 九、移除小雅与词典补词（2026-12-13 执行）

### 方案

不再使用构建时覆盖 hook。直接修改模型词典，并重新打包上传资产：

- 从 `app/src/main/assets/piper/` 移除 `xiao_ya/`。
- 直接修改 `baker/lexicon.txt` 与 `chaowen/lexicon.txt`。
- 生成 `piper-assets-v2.tar.gz`，只包含 `baker/`、`chaowen/`、`espeak-ng-data/`。
- 上传到 Release `deps-piper-v1`，更新 `.github/workflows/release.yml` 的 URL 与 SHA256。
- 删除 `piper-lexicon-overrides/` 与 `app/build.gradle.kts` 的 `patchPiperLexicons` 任务。

### 补词

- Baker：`行长 hang2 zhang3`
- Baker / 超雯统一补完整姓名：
  - `解缙`
  - `仇英`
  - `区楚良`
  - `查良镛`
  - `朴树`
  - `单田芳`

补词前已核对两个模型 `tokens.txt`，所需拼音 token 均存在。`PiperTextNormalizer` 中原来的姓名同音替换与 Baker `行长 → 航长` 特殊替换已删除。

### 资产

- 文件：`C:\Users\xyz24\AppData\Local\Temp\opencode\piper-assets-v2.tar.gz`
- 大小：`187,903,470` 字节
- SHA256：`27655751624e4f50471c203ae115cbf4c5fa392dcab97ef78967cf592b8d17a2`
- 内容检查：409 个条目；`baker` 8、`chaowen` 9、`espeak-ng-data` 392；`xiao_ya` 不存在。

### 代码

- `PiperModelManager.MODELS` 只保留 `chaowen`、`baker`。
- `PiperTextNormalizer.normalize(text)` 不再接收 `modelKey`。
- `PiperEngine.prepareText` 调用无模型参数版本。

### 验证

- `.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.PiperTextNormalizerTest"`
  - 结果：`BUILD SUCCESSFUL`。
- `.\gradlew.bat :app:compileAppDebugKotlin`
  - 结果：`BUILD SUCCESSFUL`。
- `.\gradlew.bat test`
  - 结果：`BUILD SUCCESSFUL`。
- `.\gradlew.bat lint`
  - 结果：失败；8 个错误均为既有 `MissingTranslation`（`piper_engine_name` 等），不是本次改动引入。
- 已上传：`piper-assets-v2.tar.gz` → Release `deps-piper-v1`，asset id `872707088`。
  - GitHub API 返回大小 `187,903,470` 字节。
  - GitHub API 返回 digest `sha256:27655751624e4f50471c203ae115cbf4c5fa392dcab97ef78967cf592b8d17a2`，与本地一致。
- 待执行：真机听感验收，重点确认超雯/Baker 的 `银行行长`、六个姓名及普通词语未被误伤。

### 上传后检查

已通过 GitHub API 校验：asset `piper-assets-v2.tar.gz` 的 `size` 与 `digest` 均与本地文件一致，且与 `.github/workflows/release.yml` 中的 `SHA` 一致。
