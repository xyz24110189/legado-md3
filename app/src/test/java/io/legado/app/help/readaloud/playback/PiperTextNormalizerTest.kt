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

    @Test
    fun bareYearsUseContextOnly() {
        assertEquals("公元2024年", normalize("公元2024"))
        assertEquals("公元前2024年", normalize("公元前2024"))
        assertEquals("他生于1998年", normalize("他生于1998"))
        assertEquals("二零二零年代", normalize("2020年代"))
        assertEquals("二零二四年初", normalize("2024年初"))
        assertEquals("2024", normalize("2024"))
        assertEquals("2024年", normalize("2024年"))
    }

    @Test
    fun additionalUnitsAreNormalized() {
        assertEquals("2吉字节", normalize("2GB"))
        assertEquals("500兆字节", normalize("500MB"))
        assertEquals("1太字节", normalize("1TB"))
        assertEquals("100千字节", normalize("100KB"))
        assertEquals("50赫兹", normalize("50Hz"))
        assertEquals("2千帕", normalize("2kPa"))
        assertEquals("5兆帕", normalize("5MPa"))
        assertEquals("3帕斯卡", normalize("3Pa"))
        assertEquals("12伏特", normalize("12V"))
        assertEquals("2安培", normalize("2A"))
        assertEquals("60瓦特", normalize("60W"))
        assertEquals("8欧姆", normalize("8Ω"))
        assertEquals("5牛顿", normalize("5N"))
        assertEquals("10焦耳", normalize("10J"))
        assertEquals("30分贝", normalize("30dB"))
        assertEquals("2摩尔", normalize("2mol"))
        assertEquals("3毫摩尔", normalize("3mmol"))
        assertEquals("3000转每分钟", normalize("3000rpm"))
        assertEquals("60帧每秒", normalize("60fps"))
        assertEquals("300每英寸像素", normalize("300dpi"))
        assertEquals("1公顷", normalize("1ha"))
        assertEquals("100千卡", normalize("100kcal"))
        assertEquals("2毫安时", normalize("2mAh"))
        assertEquals("3安时", normalize("3Ah"))
        assertEquals("5瓦时", normalize("5Wh"))
    }

    @Test
    fun mathSymbolsAreNormalized() {
        assertEquals("2乘3", normalize("2×3"))
        assertEquals("6除以2", normalize("6÷2"))
        assertEquals("1加1等于2", normalize("1+1=2"))
        assertEquals("负5", normalize("-5"))
        assertEquals("1约等于2", normalize("1≈2"))
        assertEquals("1大于等于2", normalize("1≥2"))
        assertEquals("1小于等于2", normalize("1≤2"))
        assertEquals("1不等于2", normalize("1≠2"))
        assertEquals("1正负2", normalize("1±2"))
        assertEquals("30度", normalize("30°"))
        assertEquals("根号2", normalize("√2"))
        assertEquals("无穷大", normalize("∞"))
    }

    @Test
    fun unsupportedSymbolsAreRemovedAndReported() {
        val result = PiperTextNormalizer.sanitize("你好😀世界★")
        assertEquals("你好世界", result.text)
        assertEquals("😀★", result.removed)
        assertEquals("Hello 2024，中国！", PiperTextNormalizer.sanitize("Hello 2024，中国！").text)
    }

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

    private fun normalize(text: String) = PiperTextNormalizer.normalize(text)
}
