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
