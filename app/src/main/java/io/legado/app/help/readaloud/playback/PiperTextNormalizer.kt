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
    private val YEAR_DIGITS = charArrayOf('零', '一', '二', '三', '四', '五', '六', '七', '八', '九')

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
    private val YEAR_CONTEXT = Regex(
        """(公元前|出生于|逝世于|成立于|毕业于|出版于|上映于|发布于|发生于|创办于|创立于|生于|卒于|死于|建于|公元)([12][0-9]{3})(?![年月日号0-9])"""
    )
    private val YEAR_SUFFIX = Regex(
        """(?<![0-9])([12][0-9]{3})(年代|年初|年底|年末|年前|年后)"""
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
        """(?i)(?<![A-Za-z])([0-9]+(?:\.[0-9]+)?)\s*(gb|mb|tb|kb|mah|mmol|kcal|km/h|m/s|kwh|khz|mhz|ghz|kpa|mpa|rpm|fps|dpi|ppi|db|pa|hz|mol|cal|wh|ah|km|kg|mg|cm|mm|ml|kw|kva|m2|m²|m3|m³|ha|l|m|v|a|w|n|j|ω|Ω|℃|°c|℉|°f)(?![A-Za-z])"""
    )
    private val UNIT_NAMES = mapOf(
        "gb" to "吉字节",
        "mb" to "兆字节",
        "tb" to "太字节",
        "kb" to "千字节",
        "mah" to "毫安时",
        "mmol" to "毫摩尔",
        "kcal" to "千卡",
        "km/h" to "公里每小时",
        "m/s" to "米每秒",
        "kwh" to "千瓦时",
        "khz" to "千赫兹",
        "mhz" to "兆赫兹",
        "ghz" to "吉赫兹",
        "kpa" to "千帕",
        "mpa" to "兆帕",
        "rpm" to "转每分钟",
        "fps" to "帧每秒",
        "dpi" to "每英寸像素",
        "ppi" to "每英寸像素",
        "db" to "分贝",
        "pa" to "帕斯卡",
        "hz" to "赫兹",
        "mol" to "摩尔",
        "cal" to "卡",
        "wh" to "瓦时",
        "ah" to "安时",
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
        "ha" to "公顷",
        "l" to "升",
        "m" to "米",
        "v" to "伏特",
        "a" to "安培",
        "w" to "瓦特",
        "n" to "牛顿",
        "j" to "焦耳",
        "ω" to "欧姆",
        "Ω" to "欧姆",
        "℃" to "摄氏度",
        "°c" to "摄氏度",
        "℉" to "华氏度",
        "°f" to "华氏度",
    )

    private val SYMBOLS = listOf(
        "≈" to "约等于",
        "≥" to "大于等于",
        "≤" to "小于等于",
        "≠" to "不等于",
        "±" to "正负",
        "×" to "乘",
        "÷" to "除以",
        "√" to "根号",
        "∞" to "无穷大",
        "=" to "等于",
        "°" to "度",
    )
    private val NEGATIVE = Regex("""(?<![0-9])-(?=[0-9])""")
    private val PLUS = Regex("""(?<=[0-9])\+(?=[0-9])""")
    private val MINUS = Regex("""(?<=[0-9])-(?=[0-9])""")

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

    private val REPEATED_PUNCTUATION = Regex("""([。！？!?，,、；;：:…])\1+""")
    private val ZERO_WIDTH = Regex("""[\u200B-\u200F\uFEFF\u2060]""")

    private val ENGLISH_WORD = Regex("""[A-Za-z]+(?:[-'’][A-Za-z]+)*""")

    /** 词表外英文按字母名读，保证至少能出声（内置模型没有拉丁字母 token）。 */
    private val LETTER_READINGS = mapOf(
        'a' to "诶", 'b' to "必", 'c' to "西", 'd' to "迪", 'e' to "伊", 'f' to "艾弗",
        'g' to "吉", 'h' to "艾尺", 'i' to "爱", 'j' to "杰", 'k' to "开", 'l' to "艾勒",
        'm' to "艾姆", 'n' to "恩", 'o' to "欧", 'p' to "屁", 'q' to "扣", 'r' to "阿尔",
        's' to "艾斯", 't' to "提", 'u' to "优", 'v' to "维", 'w' to "达布流", 'x' to "艾克斯",
        'y' to "歪", 'z' to "贼德",
    )

    /** 高频英文词/缩写的固定读法；键为小写且已去掉连字符与撇号。 */
    private val ENGLISH_READINGS = mapOf(
        "ok" to "欧开", "okay" to "欧开",
        "app" to "阿普", "apps" to "阿普斯", "wifi" to "歪菲",
        "ai" to "诶爱", "iot" to "爱欧提", "vr" to "维阿尔", "ar" to "诶阿尔",
        "iphone" to "爱疯", "ipad" to "爱派", "ipod" to "爱破", "ios" to "爱欧艾斯",
        "mac" to "麦克", "android" to "安卓", "windows" to "温豆斯", "linux" to "里纳克斯",
        "pc" to "屁西", "cpu" to "西屁优", "gpu" to "吉屁优", "usb" to "优艾斯必",
        "hdmi" to "艾尺迪艾姆爱", "pdf" to "屁迪艾弗", "ppt" to "屁屁提", "excel" to "艾克赛尔",
        "word" to "沃德", "office" to "奥菲斯", "google" to "谷歌", "github" to "吉特哈布",
        "wechat" to "微信", "qq" to "扣扣", "tiktok" to "提克托克", "youtube" to "优兔比",
        "tv" to "提维", "cd" to "西迪", "dvd" to "迪维迪", "emoji" to "伊摩吉",
        "ceo" to "西伊欧", "cfo" to "西艾弗欧", "cto" to "西提欧", "kpi" to "开屁爱",
        "gdp" to "吉迪屁", "nba" to "恩必诶", "mvp" to "艾姆维屁", "dna" to "迪恩诶",
        "rna" to "阿尔恩诶", "gps" to "吉屁艾斯", "led" to "艾尔伊迪", "sim" to "西姆",
        "tesla" to "特斯拉", "nasa" to "纳萨", "siri" to "西里", "apple" to "阿婆",
        // 按词读的常见缩写/首字母缩写词（普通全大写缩写仍走逐字母）
        "nato" to "纳托", "toefl" to "托福", "aids" to "艾滋病", "opec" to "欧佩克",
        "unesco" to "尤内斯科", "unicef" to "尤尼塞夫", "fifa" to "国际足联",
        "uefa" to "欧足联", "iso" to "伊索", "jpeg" to "杰佩格", "gif" to "吉夫",
        "asap" to "阿萨普",
    )

    private val ZHANG_VERB_CONTEXT = Regex(
        """长(?=得|着|满|不?大|起来|到|高|胖|壮|熟|齐|好|肉|知识|见识|本事|记性|个子|身体|斑|痘|皱纹|草|疮|瘤|公主|姐|嫂|媳|孙女|外孙)"""
    )
    private const val ZHANG_HOMOPHONE = "掌"

    /**
     * 把「长」在能产动词后缀前的读音固定为 zhǎng（合成时用同音字「掌」）。
     * 固定词（生长/长大/长辈/乡长等）由模型 lexicon 处理，这里只兜底词表外的组合。
     */
    fun fixPolyphones(text: String): String {
        if (text.isEmpty()) return text
        return ZHANG_VERB_CONTEXT.replace(text, ZHANG_HOMOPHONE)
    }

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

        s = YEAR_CONTEXT.replace(s) { m ->
            "${m.groupValues[1]}${m.groupValues[2]}年"
        }
        s = YEAR_SUFFIX.replace(s) { m ->
            "${yearDigits(m.groupValues[1])}${m.groupValues[2]}"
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

        s = NEGATIVE.replace(s, "负")
        s = PLUS.replace(s, "加")
        s = MINUS.replace(s, "减")
        for ((from, to) in SYMBOLS) {
            s = s.replace(from, to)
        }

        s = VERSION.replace(s) { m ->
            m.groupValues[1].replace('.', '点')
        }

        // 内置模型只有拼音 token，英文必须先转成中文读音，否则原生层会按 OOV 丢弃成静音。
        s = ENGLISH_WORD.replace(s) { m -> readEnglish(m.value) }

        s = REPEATED_PUNCTUATION.replace(s, "$1")
        s = ZERO_WIDTH.replace(s, "")

        return s
    }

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

    private fun toHalfWidth(text: String): String = buildString(text.length) {
        for (c in text) append(HALF_WIDTH[c] ?: c)
    }

    private fun yearDigits(text: String): String = buildString(text.length) {
        for (c in text) {
            if (c in '0'..'9') append(YEAR_DIGITS[c - '0'])
        }
    }

    private fun phoneDigits(text: String): String = buildString(text.length) {
        for (c in text) {
            if (c in '0'..'9') append(DIGITS[c - '0'])
        }
    }

    data class SanitizedText(val text: String, val removed: String)

    fun sanitize(text: String): SanitizedText {
        if (text.isEmpty()) return SanitizedText(text, "")
        val kept = StringBuilder(text.length)
        val removed = StringBuilder()
        for (c in text) {
            if (isSupported(c)) kept.append(c) else removed.append(c)
        }
        return SanitizedText(kept.toString(), removed.toString())
    }

    private fun isSupported(c: Char): Boolean {
        if (c.isWhitespace()) return true
        if (c in '\u4E00'..'\u9FFF') return true
        if (c in '\u3400'..'\u4DBF') return true
        if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9') return true
        return c in SUPPORTED_PUNCTUATION
    }

    private val SUPPORTED_PUNCTUATION =
        """，。！？；：、,.!?;:()（）【】《》〈〉“”‘’"'—…·-+/%#@&*[]{}"""
}
