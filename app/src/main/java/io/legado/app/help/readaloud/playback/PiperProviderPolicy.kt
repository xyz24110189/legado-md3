package io.legado.app.help.readaloud.playback

/**
 * 推理后端（ORT provider）候选策略。
 *
 * 纯函数，便于 JVM 单测：给定 GPU 开关、是否模拟器与已知"坏"后端，返回按优先级排序的候选。
 *
 * 返回空列表表示**所有兜底都被崩溃自愈禁用**——调用方必须直接抛 Java 异常，
 * 绝不能"再试一次"：原生崩溃 (SIGABRT) 不可捕获，重试只会变成每次启动都崩。
 */
internal object PiperProviderPolicy {

    /** 优先级从高到低。 */
    val ALL = listOf("nnapi", "xnnpack", "cpu")

    fun candidates(
        nnapiEnabled: Boolean,
        isEmulator: Boolean,
        bad: Set<String>,
    ): List<String> = ALL.filter { provider ->
        provider !in bad && !(provider == "nnapi" && (!nnapiEnabled || isEmulator))
    }
}
