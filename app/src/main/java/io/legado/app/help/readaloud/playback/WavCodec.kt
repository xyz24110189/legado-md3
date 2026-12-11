package io.legado.app.help.readaloud.playback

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
        val out = ByteBuffer.allocate(WAV_HEADER_SIZE + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        out.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray())
        out.put("fmt ".toByteArray()).putInt(16)
            .putShort(1.toShort()).putShort(1.toShort())
            .putInt(sampleRate).putInt(sampleRate * 2)
            .putShort(2.toShort()).putShort(16.toShort())
        out.put("data".toByteArray()).putInt(pcm.size).put(pcm)
        return out.array()
    }
}
