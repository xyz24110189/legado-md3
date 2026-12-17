package io.legado.app.help.readaloud.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 内置 Piper 中文模型走 sherpa CharacterLexicon（chaowen: use_g2pw，baker: jieba），
 * 会读取 piper_lexicon/<model>.txt。词表重复词条先到先得，缺失词回退到单字读音。
 * 这里以数据回归测试守住两类问题：
 * 1. 高频多音词的读音；
 * 2. 词条里出现 tokens.txt 不存在的 token（原生层会静默丢词导致漏读）。
 */
class PiperLexiconTest {

    private data class ModelData(
        val entries: Map<String, List<String>>,
        val tokens: Set<String>,
    )

    private fun assetFile(relative: String): File {
        val candidates = listOf(File("src/main/assets/$relative"), File("app/src/main/assets/$relative"))
        return candidates.firstOrNull { it.isFile }
            ?: error("asset not found: $relative (cwd=${File(".").absolutePath})")
    }

    private fun readTokens(model: String): Set<String> =
        requireNotNull(javaClass.getResourceAsStream("/piper_tokens/$model.txt")) {
            "missing test fixture piper_tokens/$model.txt"
        }.bufferedReader().useLines { lines ->
            lines.mapNotNull { it.trim().split(Regex("\\s+")).firstOrNull() }.toSet()
        }

    private fun parseLine(model: String, line: String): Pair<String, List<String>>? {
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.size < 2) return null
        val word = parts[0]
        val raw = parts.drop(1)
        val syllables = if (model == "chaowen") {
            val groups = raw.chunkedBySeparator()
            groups.map { group ->
                val bodyTokens = if (group.first() == "Ø") group.drop(1).dropLast(1) else group.dropLast(1)
                bodyTokens.joinToString("") + group.last()
            }
        } else {
            raw.map { token ->
                if (token.lastOrNull()?.isDigit() == true) token else token + "5"
            }
        }
        return word to syllables
    }

    private fun List<String>.chunkedBySeparator(): List<List<String>> {
        val result = ArrayList<List<String>>()
        var current = ArrayList<String>()
        for (token in this) {
            if (token == "_") {
                if (current.isNotEmpty()) {
                    result.add(current)
                    current = ArrayList()
                }
            } else {
                current.add(token)
            }
        }
        if (current.isNotEmpty()) result.add(current)
        return result
    }

    private fun load(model: String): ModelData {
        val tokens = readTokens(model)
        val entries = LinkedHashMap<String, List<String>>()
        for (line in assetFile("piper_lexicon/$model.txt").readLines()) {
            val parsed = parseLine(model, line) ?: continue
            val (word, syllables) = parsed
            if (entries.containsKey(word)) {
                throw AssertionError("$model lexicon has duplicate word: $word")
            }
            entries[word] = syllables
            if (model == "chaowen") {
                val rawTokens = line.trim().split(Regex("\\s+")).drop(1).filter { it != "_" }
                for (token in rawTokens) {
                    if (token !in tokens) {
                        throw AssertionError("$model lexicon token '$token' not in tokens.txt (word=$word)")
                    }
                }
            } else {
                val rawTokens = line.trim().split(Regex("\\s+")).drop(1)
                for (token in rawTokens) {
                    if (token !in tokens) {
                        throw AssertionError("$model lexicon token '$token' not in tokens.txt (word=$word)")
                    }
                }
            }
            val cjk = word.all { it in '\u4E00'..'\u9FFF' }
            if (cjk && syllables.size != word.length) {
                throw AssertionError("$model lexicon syllable count mismatch: $word -> $syllables")
            }
        }
        return ModelData(entries, tokens)
    }

    private val commonExpected = mapOf(
        "教育" to listOf("jiao4", "yu4"),
        "教室" to listOf("jiao4", "shi4"),
        "教师" to listOf("jiao4", "shi1"),
        "教授" to listOf("jiao4", "shou4"),
        "教材" to listOf("jiao4", "cai2"),
        "常识" to listOf("chang2", "shi2"),
        "意识" to listOf("yi4", "shi2"),
        "中间" to listOf("zhong1", "jian1"),
        "下载" to listOf("xia4", "zai4"),
        "上传" to listOf("shang4", "chuan2"),
        "旋转" to listOf("xuan2", "zhuan3"),
        "麻将" to listOf("ma2", "jiang1"),
        "弹幕" to listOf("dan4", "mu4"),
        "差旅" to listOf("cha4", "lv3"),
        "调性" to listOf("diao4", "xing4"),
        "工作" to listOf("gong1", "zuo4"),
        "两只" to listOf("liang3", "zhi1"),
        "还有" to listOf("hai2", "you3"),
        "藏传佛教" to listOf("cang2", "chuan2", "fo2", "jiao4"),
        "一" to listOf("yi1"),
        "识" to listOf("shi2"),
        "一只" to listOf("yi4", "zhi1"),
    )

    @Test
    fun `chaowen lexicon fixes common polyphone words`() {
        val data = load("chaowen")
        for ((word, expected) in commonExpected) {
            assertEquals("chaowen: $word", expected, data.entries[word])
        }
        assertEquals(listOf("ji3", "yu3"), data.entries["给予"])
        assertEquals(listOf("juan3", "qi3"), data.entries["卷起"])
    }

    @Test
    fun `baker lexicon fixes common polyphone words`() {
        val data = load("baker")
        for ((word, expected) in commonExpected) {
            assertEquals("baker: $word", expected, data.entries[word])
        }
        // baker 词表沿用 3-3 变调约定
        assertEquals(listOf("ji2", "yu3"), data.entries["给予"])
        assertEquals(listOf("juan2", "qi3"), data.entries["卷起"])
    }
}
