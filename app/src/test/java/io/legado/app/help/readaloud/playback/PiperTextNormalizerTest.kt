package io.legado.app.help.readaloud.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
    fun englishWordsUseChineseReadings() {
        assertEquals("欧开", normalize("OK"))
        assertEquals("欧开", normalize("ok"))
        assertEquals("用爱疯拍的迪恩诶报告", normalize("用iPhone拍的DNA报告"))
        assertEquals("连上歪菲", normalize("连上Wi-Fi"))
        assertEquals("打开阿普", normalize("打开APP"))
    }

    @Test
    fun unknownEnglishSpellsLetters() {
        assertEquals("贼德提伊", normalize("ZTE"))
        assertEquals("必超和提恤", normalize("B超和T恤"))
        assertEquals("诶股", normalize("A股"))
    }

    @Test
    fun englishNextToDigitsKeepsDigitsForFst() {
        assertEquals("3迪打印", normalize("3D打印"))
        assertEquals("2吉字节", normalize("2GB"))
    }

    @Test
    fun normalizedTextHasNoAsciiLetters() {
        val text = "打开APP，连上Wi-Fi，用iPhone看NBA，CPU占用80%，2GB内存，ZTE手机"
        val out = normalize(text)
        assertTrue("仍有拉丁字母: $out", out.none { it in 'a'..'z' || it in 'A'..'Z' })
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

    @Test
    fun zhangVerbFormsUseZhangHomophone() {
        assertEquals("他掌得真高", fix("他长得真高"))
        assertEquals("掌着一双眼睛", fix("长着一双眼睛"))
        assertEquals("掌满了青苔", fix("长满了青苔"))
        assertEquals("掌不大", fix("长不大"))
        assertEquals("掌起来", fix("长起来"))
        assertEquals("掌到两米", fix("长到两米"))
        assertEquals("掌高了", fix("长高了"))
        assertEquals("掌胖了", fix("长胖了"))
        assertEquals("掌壮了", fix("长壮了"))
        assertEquals("掌熟了", fix("长熟了"))
        assertEquals("掌齐了", fix("长齐了"))
        assertEquals("掌好了", fix("长好了"))
        assertEquals("掌大了", fix("长大了"))
        assertEquals("掌肉", fix("长肉"))
        assertEquals("掌知识", fix("长知识"))
        assertEquals("掌见识", fix("长见识"))
        assertEquals("掌本事", fix("长本事"))
        assertEquals("掌记性", fix("长记性"))
        assertEquals("掌个子", fix("长个子"))
        assertEquals("掌身体", fix("长身体"))
        assertEquals("掌斑", fix("长斑"))
        assertEquals("掌痘", fix("长痘"))
        assertEquals("掌皱纹", fix("长皱纹"))
        assertEquals("掌草", fix("长草"))
        assertEquals("掌疮", fix("长疮"))
        assertEquals("掌瘤", fix("长瘤"))
        assertEquals("掌公主", fix("长公主"))
        assertEquals("掌姐", fix("长姐"))
        assertEquals("掌嫂", fix("长嫂"))
        assertEquals("掌媳", fix("长媳"))
        assertEquals("掌孙女", fix("长孙女"))
        assertEquals("掌外孙", fix("长外孙"))
    }

    @Test
    fun changWordsAreNotTouchedByPolyphoneRule() {
        assertEquals("长江", fix("长江"))
        assertEquals("长城", fix("长城"))
        assertEquals("身长", fix("身长"))
        assertEquals("很长", fix("很长"))
        assertEquals("长久", fix("长久"))
        assertEquals("长治久安", fix("长治久安"))
    }

    private fun normalize(text: String) = PiperTextNormalizer.normalize(text)

    private fun fix(text: String) = PiperTextNormalizer.fixPolyphones(text)
}
