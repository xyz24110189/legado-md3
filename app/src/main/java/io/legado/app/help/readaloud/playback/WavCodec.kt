package io.legado.app.help.readaloud.playback

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

object WavCodec {

    const val WAV_HEADER_SIZE = 44

    fun floatToPcm16(samples: FloatArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) {
            val v = (s.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt()
            buf.putShort(v.toShort())
        }
        return out
    }

    fun pcm16ToWav(pcm: ByteArray, sampleRate: Int): ByteArray {
        val out = ByteArray(WAV_HEADER_SIZE + pcm.size)
        header(sampleRate, pcm.size).copyInto(out)
        pcm.copyInto(out, WAV_HEADER_SIZE)
        return out
    }

    /**
     * 原子落盘：先写 `<target>.tmp`，成功后 rename 到目标。
     * 进程被杀只会留下一个 .tmp，不会产生"长度合法但内容截断"的假缓存。
     */
    fun writeWavAtomically(target: File, pcm: ByteArray, sampleRate: Int): Boolean {
        target.parentFile?.mkdirs()
        val tmp = File(target.absolutePath + ".tmp")
        return runCatching {
            tmp.writeBytes(pcm16ToWav(pcm, sampleRate))
            runCatching { target.delete() }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            target.length() > WAV_HEADER_SIZE
        }.getOrElse {
            tmp.delete()
            false
        }
    }

    /** 就地回填 44 字节 RIFF 头（流式边写边落盘时用）。 */
    fun writeWavHeader(out: RandomAccessFile, sampleRate: Int, dataBytes: Int) {
        out.seek(0)
        out.write(header(sampleRate, dataBytes))
    }

    private fun header(sampleRate: Int, dataBytes: Int): ByteArray =
        ByteBuffer.allocate(WAV_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(36 + dataBytes)
            put("WAVE".toByteArray())
            put("fmt ".toByteArray())
            putInt(16)
            putShort(1.toShort())
            putShort(1.toShort())
            putInt(sampleRate)
            putInt(sampleRate * 2)
            putShort(2.toShort())
            putShort(16.toShort())
            put("data".toByteArray())
            putInt(dataBytes)
        }.array()
}
