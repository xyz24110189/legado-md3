package io.legado.app.help.readaloud.playback

import android.content.Context
import io.legado.app.constant.AppLog
import io.legado.app.domain.model.readaloud.SpeechRoleType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile

/**
 * Piper 合成输出 WAV 文件，供 HttpReadAloudService 的 ExoPlayer 播放。
 *
 * - 「同一引擎不可重入」的互斥在进程级 [PiperEnginePool]（sherpa 的 OfflineTts 非线程安全）；
 *   这里的 [semaphore] 只做节流：同一时刻只跑一个合成任务，避免 CPU/内存叠加。
 * - 流式与非流式都经过 [PiperProsodyRenderer]，保证「首段流式」与「缓存复用」听起来一致。
 */
class PiperTtsFileSynthesizer(
    context: Context,
    private val synthesisGate: PiperSynthesisGate? = null,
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
    ): Boolean {
        synthesisGate?.awaitOpen()
        return semaphore.withPermit {
            synthesizeGated(
                text, output, baseSpeed, roleType, emotion, trailingSilenceMs, modelKey,
            )
        }
    }

    private suspend fun synthesizeGated(
        text: String,
        output: File,
        baseSpeed: Float,
        roleType: SpeechRoleType,
        emotion: String,
        trailingSilenceMs: Int,
        modelKey: String,
    ): Boolean = withContext(Dispatchers.IO) {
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
                WavCodec.writeWavAtomically(
                    target = output,
                    pcm = WavCodec.floatToPcm16(samples),
                    sampleRate = sampleRate,
                )
            }.getOrElse {
                if (it is CancellationException) throw it
                AppLog.put("PiperTtsFileSynthesizer: 合成异常 ${it.localizedMessage}", it)
                false
            }
        } ?: false
    }

    /** 引擎生命周期归进程级池管理，这里无需释放。 */
    suspend fun close() = Unit

    /**
     * 流式合成：按韵律层切子句，逐子句流式产出 PCM，子句间/句末插入静音块，
     * 同时用临时文件 + rename 写出完整缓存（不会产生半截文件）。
     * onChunk 在 IO 线程同步回调，必须快速返回（通常投递到队列即可）。
     * 返回 true 表示至少产出一个块且完整缓存写成功。
     */
    suspend fun synthesizeStreaming(
        text: String,
        roleType: SpeechRoleType,
        emotion: String,
        baseSpeed: Float,
        trailingSilenceMs: Int,
        modelKey: String,
        chunkDir: File,
        fullOutput: File,
        onChunk: (index: Int, file: File) -> Unit,
    ): Boolean {
        synthesisGate?.awaitOpen()
        return semaphore.withPermit {
            synthesizeStreamingGated(
                text, roleType, emotion, baseSpeed, trailingSilenceMs,
                modelKey, chunkDir, fullOutput, onChunk,
            )
        }
    }

    private suspend fun synthesizeStreamingGated(
        text: String,
        roleType: SpeechRoleType,
        emotion: String,
        baseSpeed: Float,
        trailingSilenceMs: Int,
        modelKey: String,
        chunkDir: File,
        fullOutput: File,
        onChunk: (index: Int, file: File) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        PiperEnginePool.withEngine(appContext, modelKey) { engine ->
            runCatching {
                streamClauses(
                    engine = engine,
                    text = text,
                    roleType = roleType,
                    emotion = emotion,
                    baseSpeed = baseSpeed,
                    trailingSilenceMs = trailingSilenceMs,
                    chunkDir = chunkDir,
                    fullOutput = fullOutput,
                    onChunk = onChunk,
                )
            }.getOrElse {
                if (it is CancellationException) throw it
                AppLog.put("PiperStreaming failed: ${it.localizedMessage}", it)
                false
            }
        } ?: false
    }

    private suspend fun streamClauses(
        engine: PiperEngine,
        text: String,
        roleType: SpeechRoleType,
        emotion: String,
        baseSpeed: Float,
        trailingSilenceMs: Int,
        chunkDir: File,
        fullOutput: File,
        onChunk: (index: Int, file: File) -> Unit,
    ): Boolean {
        val clauses = PiperProsodyRenderer.splitClauses(text)
        if (clauses.isEmpty()) return false
        chunkDir.mkdirs()
        val sampleRate = engine.sampleRate()
        val tmp = File(fullOutput.absolutePath + ".tmp")
        tmp.parentFile?.mkdirs()

        var index = 0
        var emitted = 0
        var writeFailed = false

        val complete = try {
            RandomAccessFile(tmp, "rw").use { full ->
                full.setLength(0)
                full.write(ByteArray(WavCodec.WAV_HEADER_SIZE))

                fun emit(samples: FloatArray) {
                    val pcm = WavCodec.floatToPcm16(samples)
                    full.write(pcm)
                    val chunk = File(chunkDir, "chunk_${index}.wav")
                    chunk.writeBytes(WavCodec.pcm16ToWav(pcm, sampleRate))
                    onChunk(index, chunk)
                    index++
                    emitted++
                }

                for ((clauseIndex, clause) in clauses.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    synthesisGate?.awaitOpen()
                    var clauseHadAudio = false
                    val callback = PiperChunkCallback { samples ->
                        try {
                            if (samples.isNotEmpty()) clauseHadAudio = true
                            val shaped = PiperProsodyRenderer.shapeClauseAudio(samples, sampleRate)
                            if (shaped.isNotEmpty()) emit(shaped)
                            1
                        } catch (t: Throwable) {
                            AppLog.put("PiperStreaming chunk failed: ${t.localizedMessage}", t)
                            writeFailed = true
                            0
                        }
                    }
                    engine.synthesizeWithCallback(
                        clause,
                        PiperProsodyRenderer.speedFor(clause, roleType, emotion, baseSpeed),
                        callback,
                    )
                    if (writeFailed) return@use false
                    if (!clauseHadAudio) {
                        AppLog.put("PiperStreaming 子句无音频，放弃整段: '${clause.take(30)}'")
                        return@use false
                    }
                    val gapMs = if (clauseIndex < clauses.lastIndex) {
                        PiperProsodyRenderer.silenceMsFor(clause)
                    } else {
                        trailingSilenceMs
                    }
                    if (gapMs > 0) {
                        emit(PiperProsodyRenderer.silenceSamples(gapMs, sampleRate))
                    }
                }
                val dataBytes = (full.length() - WavCodec.WAV_HEADER_SIZE).toInt()
                WavCodec.writeWavHeader(full, sampleRate, dataBytes)
                true
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }

        if (!complete) {
            tmp.delete()
            return false
        }
        runCatching { fullOutput.delete() }
        if (!tmp.renameTo(fullOutput)) {
            tmp.copyTo(fullOutput, overwrite = true)
            tmp.delete()
        }
        return true
    }
}
