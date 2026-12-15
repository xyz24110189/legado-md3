package io.legado.app.help.readaloud.playback

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

class WavCodecTest {

    @Test
    fun floatToPcm16_clampsAndLittleEndian() {
        val pcm = WavCodec.floatToPcm16(floatArrayOf(0f, 1f, -1f, 2f, -2f))
        val buf = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0, buf.short.toInt())
        assertEquals(Short.MAX_VALUE.toInt(), buf.short.toInt())
        assertEquals((-Short.MAX_VALUE).toInt(), buf.short.toInt())
        assertEquals(Short.MAX_VALUE.toInt(), buf.short.toInt())
        assertEquals((-Short.MAX_VALUE).toInt(), buf.short.toInt())
    }

    @Test
    fun pcm16ToWav_writesValidHeaderAndPayload() {
        val pcm = byteArrayOf(1, 2, 3, 4)
        val wav = WavCodec.pcm16ToWav(pcm, 22050)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
        val buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + pcm.size, buf.getInt(4))
        assertEquals(16, buf.getInt(16))
        assertEquals(1, buf.getShort(20).toInt())
        assertEquals(1, buf.getShort(22).toInt())
        assertEquals(22050, buf.getInt(24))
        assertEquals(22050 * 2, buf.getInt(28))
        assertEquals(2, buf.getShort(32).toInt())
        assertEquals(16, buf.getShort(34).toInt())
        assertEquals(pcm.size, buf.getInt(40))
        assertArrayEquals(pcm, wav.copyOfRange(44, wav.size))
    }

    @Test
    fun writeWavAtomically_producesPlayableFileAndNoTemp() {
        val dir = Files.createTempDirectory("wavcodec").toFile()
        val target = File(dir, "out.wav")
        val pcm = byteArrayOf(1, 2, 3, 4)
        try {
            assertTrue(WavCodec.writeWavAtomically(target, pcm, 8000))
            assertArrayEquals(WavCodec.pcm16ToWav(pcm, 8000), target.readBytes())
            assertFalse(File(target.absolutePath + ".tmp").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun writeWavHeader_patchesSizeFields() {
        val dir = Files.createTempDirectory("wavheader").toFile()
        val target = File(dir, "stream.wav")
        try {
            target.writeBytes(ByteArray(WavCodec.WAV_HEADER_SIZE) + ByteArray(6))
            RandomAccessFile(target, "rw").use { raf ->
                WavCodec.writeWavHeader(raf, 22050, 6)
            }
            val buf = ByteBuffer.wrap(target.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(36 + 6, buf.getInt(4))
            assertEquals(6, buf.getInt(40))
            assertEquals(22050, buf.getInt(24))
        } finally {
            dir.deleteRecursively()
        }
    }
}
