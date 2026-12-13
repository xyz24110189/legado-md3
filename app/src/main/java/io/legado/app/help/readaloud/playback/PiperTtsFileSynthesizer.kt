package io.legado.app.help.readaloud.playback

import android.content.Context
import io.legado.app.constant.AppLog
import io.legado.app.domain.model.readaloud.SpeechRoleType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Piper 合成输出 WAV 文件，供 HttpReadAloudService 的 ExoPlayer 播放。
 *
 * 引擎实例由进程级 [PiperEnginePool] 持有（跨服务销毁重建复用），
 * 这里只用 [Semaphore] 限制合成并发，避免多个推理请求叠加内存/CPU 压力。
 */
class PiperTtsFileSynthesizer(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val semaphore = Semaphore(1)

    /** 合成一段文本为 WAV 文件（含韵律：切句/逐句语速/停顿）。modelKey 对应 [PiperModelManager.MODELS] 的 key。 */
    suspend fun synthesize(
        text: String,
        output: File,
        baseSpeed: Float = 1f,
        roleType: SpeechRoleType = SpeechRoleType.Unknown,
        emotion: String = "",
        trailingSilenceMs: Int = 0,
        modelKey: String = PiperModelManager.MODELS.first().key,
    ): Boolean = semaphore.withPermit {
        withContext(Dispatchers.IO) {
            PiperEnginePool.withEngine(appContext, modelKey) { engine ->
                runCatching {
                    val sampleRate = engine.sampleRate()
                    val samples = PiperProsodyRenderer.render(
                        text = text,
                        roleType = roleType,
                        emotion = emotion,
                        baseSpeed = baseSpeed,
                        sampleRate = sampleRate,
                        trailingSilenceMs = trailingSilenceMs,
                        synthesize = { clause, speed -> engine.synthesize(clause, speed) },
                    )
                    if (samples.isEmpty()) {
                        AppLog.put("PiperTtsFileSynthesizer: 空采样 text='${text.take(50)}'")
                        return@runCatching false
                    }
                    output.parentFile?.mkdirs()
                    val wav = WavCodec.pcm16ToWav(WavCodec.floatToPcm16(samples), sampleRate)
                    output.writeBytes(wav)
                    output.length() > 0L
                }.getOrElse {
                    AppLog.put("PiperTtsFileSynthesizer: 合成异常 ${it.localizedMessage}", it)
                    false
                }
            } ?: false
        }
    }

    /**
     * 原有的引擎生命周期随服务销毁而结束；现由进程级 [PiperEnginePool] 管理，
     * 服务停止不再释放引擎，下次朗读免去数秒的模型重新加载。
     */
    suspend fun close() {
    }

    /**
     * 流式合成：每个回调块写成独立 WAV（已知长度），并合并写入完整缓存文件。
     * onChunk 在 IO 线程同步回调，必须快速返回（通常投递到队列即可）。
     * 返回 true 表示至少产出一个块且完整缓存写成功。
     */
    suspend fun synthesizeStreaming(
        text: String,
        speed: Float,
        modelKey: String,
        chunkDir: File,
        fullOutput: File,
        onChunk: (index: Int, file: File) -> Unit,
    ): Boolean = semaphore.withPermit {
        withContext(Dispatchers.IO) {
            PiperEnginePool.withEngine(appContext, modelKey) { engine ->
                runCatching {
                    chunkDir.mkdirs()
                    val sampleRate = engine.sampleRate()
                    val merged = java.io.ByteArrayOutputStream()
                    var index = 0
                    val callback = PiperChunkCallback { samples ->
                        try {
                            val pcm = WavCodec.floatToPcm16(samples)
                            val chunkFile = File(chunkDir, "chunk_${index}.wav")
                            chunkFile.writeBytes(WavCodec.pcm16ToWav(pcm, sampleRate))
                            merged.write(pcm)
                            val current = index
                            index++
                            onChunk(current, chunkFile)
                            1
                        } catch (t: Throwable) {
                            AppLog.put("PiperStreaming chunk failed: ${t.localizedMessage}", t)
                            0
                        }
                    }
                    val produced = engine.synthesizeWithCallback(text, speed, callback)
                    if (index <= 0) {
                        runCatching { fullOutput.delete() }
                        return@runCatching false
                    }
                    ensureActive()
                    val mergedBytes = merged.toByteArray()
                    if (produced.size * 2 != mergedBytes.size) {
                        AppLog.put(
                            "PiperStreaming incomplete: merged=${mergedBytes.size} produced=${produced.size * 2}"
                        )
                        runCatching { fullOutput.delete() }
                        return@runCatching false
                    }
                    fullOutput.parentFile?.mkdirs()
                    fullOutput.writeBytes(WavCodec.pcm16ToWav(mergedBytes, sampleRate))
                    true
                }.getOrElse {
                    AppLog.put("PiperStreaming failed: ${it.localizedMessage}", it)
                    false
                }
            } ?: false
        }
    }
}
