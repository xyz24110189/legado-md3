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
