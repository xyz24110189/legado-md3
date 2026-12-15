package io.legado.app.help.readaloud.playback

/**
 * 内置 Piper（sherpa-onnx VITS/Matcha）中文模型元数据。
 * 模型直接从 `assets/piper/<key>/` 读取，不拷贝到 filesDir。
 */
object PiperModelManager {

    const val ESPEAK_DATA = "espeak-ng-data"

    /** 模型家族：决定 PiperEngine 如何构造 sherpa 配置。 */
    enum class ModelKind {
        /** VITS + espeak-ng-data 前端（piper 系列）。 */
        VITS_ESPEAK,

        /** Matcha 扩散声学模型 + 声码器 + lexicon 前端。 */
        MATCHA,
    }

    data class PiperModel(
        val key: String,
        val displayName: String,
        val kind: ModelKind = ModelKind.VITS_ESPEAK,
        /** 推理线程数上限；实际线程数由 [numThreadsFor] 按 CPU 核数收敛。 */
        val numThreads: Int = 4,
    )

    val MODELS = listOf(
        PiperModel("chaowen", "超雯"),
        PiperModel("baker", "Baker 播音女声", ModelKind.MATCHA),
    )

    /** 未知模型 key 的线程数上限。 */
    private const val DEFAULT_NUM_THREADS = 4
    private val CPU_CORES: Int = Runtime.getRuntime().availableProcessors()

    fun kindOf(key: String): ModelKind =
        MODELS.firstOrNull { it.key == key }?.kind ?: ModelKind.VITS_ESPEAK

    fun numThreadsOf(key: String): Int {
        val cap = MODELS.firstOrNull { it.key == key }?.numThreads ?: DEFAULT_NUM_THREADS
        return numThreadsFor(cap, CPU_CORES)
    }

    /** 纯函数：上限与核数决定实际线程数（至少 2，且不超过核数的一半，避免和播放线程抢 CPU）。 */
    internal fun numThreadsFor(cap: Int, cores: Int): Int =
        cap.coerceIn(2, maxOf(2, cores / 2))

    fun isSupported(key: String): Boolean = MODELS.any { it.key == key }
}
