package io.legado.app.help.readaloud.playback

import io.legado.app.domain.model.readaloud.SpeechEmotion
import io.legado.app.domain.model.readaloud.SpeechRoleType
import kotlin.math.abs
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
    const val VERSION = "piper-prosody-v2"

    /** 判定为静音的幅度阈值（约 -44 dBFS），只裁掉真正无声的边缘。 */
    const val EDGE_SILENCE_THRESHOLD = 0.006f

    /** 裁剪后保留的边缘 padding（毫秒），保住爆破音起音。 */
    const val EDGE_KEEP_MS = 16

    /** 子句首尾线性淡入淡出时长（毫秒），避免拼接爆音。 */
    const val FADE_MS = 8

    private val STRONG_BREAKS = charArrayOf('。', '！', '？', '!', '?', '…', '；', ';', '—')
    private val SECONDARY_BREAKS = charArrayOf('，', ',', '、', '：', ':')
    private val CLOSING_QUOTES = charArrayOf('”', '’', '"', '』', '」', '）', ')')
    /**
     * 单个子句的最大字数。VITS 对长句语调会发平，且首块回调延迟随字数线性增长；
     * 60 字在「停顿自然」与「推理次数/首声延迟」之间更平衡。
     */
    private const val MAX_CLAUSE_CHARS = 60

    /** 按强标点把文本切成子句，标点保留在子句末尾。 */
    fun splitClauses(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val clauses = ArrayList<String>()
        val buffer = StringBuilder()
        for (ch in text) {
            buffer.append(ch)
            if (ch in STRONG_BREAKS && buffer.isNotEmpty()) {
                clauses.add(buffer.toString())
                buffer.setLength(0)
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
        val base = when (lastSpokenChar(text)) {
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

    /** 生成 [ms] 毫秒的静音 PCM（float32），供流式合成插入子句间停顿。 */
    fun silenceSamples(ms: Int, sampleRate: Int): FloatArray =
        FloatArray(msToSamples(ms, sampleRate))

    /**
     * 子句音频整形：裁掉首尾近静音并保留少量 padding，再施加首尾线性淡入淡出。
     * 全静音返回空数组；长度不足时淡入淡出自动缩短，不会把音频裁短。
     */
    fun shapeClauseAudio(samples: FloatArray, sampleRate: Int): FloatArray {
        if (samples.isEmpty() || sampleRate <= 0) return samples
        var first = -1
        var last = -1
        for (i in samples.indices) {
            if (abs(samples[i]) >= EDGE_SILENCE_THRESHOLD) {
                if (first < 0) first = i
                last = i
            }
        }
        if (first < 0) return FloatArray(0)
        val keep = msToSamples(EDGE_KEEP_MS, sampleRate)
        val start = (first - keep).coerceAtLeast(0)
        val end = (last + 1 + keep).coerceAtMost(samples.size)
        val len = end - start
        val out = samples.copyOfRange(start, end)
        val fade = msToSamples(FADE_MS, sampleRate).coerceAtMost(len / 2)
        if (fade > 0) {
            for (i in 0 until fade) {
                val gain = i.toFloat() / fade
                out[i] *= gain
                out[len - 1 - i] *= gain
            }
        }
        return out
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
            val samples = shapeClauseAudio(
                synthesize(clause, speedFor(clause, roleType, emotion, baseSpeed)),
                sampleRate,
            )
            if (samples.isNotEmpty()) {
                pieces.add(samples)
                total += samples.size
            }
            if (index < clauses.lastIndex) {
                val silence = silenceSamples(silenceMsFor(clause), sampleRate)
                if (silence.isNotEmpty()) {
                    pieces.add(silence)
                    total += silence.size
                }
            }
        }
        if (trailingSilenceMs > 0) {
            val silence = silenceSamples(trailingSilenceMs, sampleRate)
            if (silence.isNotEmpty()) {
                pieces.add(silence)
                total += silence.size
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
