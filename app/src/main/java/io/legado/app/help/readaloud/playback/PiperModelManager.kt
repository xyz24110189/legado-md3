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
        /** ONNX Runtime 推理线程数；medium 级模型 4 线程比 2 线程快约 35%。 */
        val numThreads: Int = 4,
    )

    val MODELS = listOf(
        PiperModel("xiao_ya", "小雅"),
        PiperModel("chaowen", "超雯"),
        PiperModel("baker", "Baker 播音女声", ModelKind.MATCHA),
    )

    fun kindOf(key: String): ModelKind =
        MODELS.firstOrNull { it.key == key }?.kind ?: ModelKind.VITS_ESPEAK

    fun numThreadsOf(key: String): Int =
        MODELS.firstOrNull { it.key == key }?.numThreads ?: 2

    fun isSupported(key: String): Boolean = MODELS.any { it.key == key }
}
