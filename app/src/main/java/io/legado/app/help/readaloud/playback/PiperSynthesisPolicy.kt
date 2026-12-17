package io.legado.app.help.readaloud.playback

/**
 * Piper 离线合成在朗读服务里的资源额度。
 *
 * Piper 是本地 CPU 推理，单次合成成本远高于网络 TTS；章节预下载与当前章预合成
 * 若沿用网络 TTS 的大额度，会在后台持续跑满 CPU、明显耗电，且跳过段落时白做。
 * 这里用纯函数收敛额度，非 Piper 引擎保持原配置不变。
 */
object PiperSynthesisPolicy {

    /** Piper 会话最多预下载后续章节数。 */
    const val PREDOWNLOAD_CHAPTERS = 1

    /** Piper 章节内预合成并发上限。 */
    const val PRE_SYNTHESIS_CONCURRENCY = 1

    /** 当前章最多提前合成的 cue 数（含正在播放 / 即将播放的）。 */
    const val CURRENT_CHAPTER_LOOKAHEAD = 4

    fun preDownloadChapters(isPiper: Boolean, configured: Int): Int =
        if (isPiper) configured.coerceIn(0, PREDOWNLOAD_CHAPTERS) else configured

    fun preSynthesisConcurrency(isPiper: Boolean, configured: Int): Int =
        if (isPiper) PRE_SYNTHESIS_CONCURRENCY else configured.coerceIn(1, 8)

    fun currentChapterLookahead(isPiper: Boolean): Int =
        if (isPiper) CURRENT_CHAPTER_LOOKAHEAD else Int.MAX_VALUE
}
