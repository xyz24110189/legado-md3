package io.legado.app.help.readaloud.playback

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.wav.WavExtractor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 临时 Spike B：验证 ExoPlayer 播放增量 WAV。
 * - exoPlayerPlaysGrowingWav：未知长度（data=0xFFFFFFFF）+ 回调增量喂 PCM16。
 * - exoPlayerPlaysFiniteWav：对照，已知长度（同一 PipedDataSource），用于隔离问题。
 * 回调使用 [StreamingCallback]（JNI 要求返回装箱 Integer），返回 1 表示继续。
 * 验证后删除，不合并。
 */
@RunWith(AndroidJUnit4::class)
class ExoPlayerGrowingWavSpikeTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val tag = "PiperSpike"

    private class PipedDataSource(
        private val input: PipedInputStream,
        private val uri: Uri,
    ) : BaseDataSource(true) {

        private var opened = false

        override fun open(dataSpec: DataSpec): Long {
            opened = true
            transferStarted(dataSpec)
            return C.LENGTH_UNSET.toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (!opened) return C.RESULT_END_OF_INPUT
            val n = input.read(buffer, offset, length)
            if (n == -1) return C.RESULT_END_OF_INPUT
            bytesTransferred(n)
            return n
        }

        override fun getUri(): Uri = uri

        override fun close() {
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }

    private fun unknownLengthWavHeader(sampleRate: Int): ByteArray {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(0xFFFFFFFF.toInt())
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1)
            .putInt(sampleRate).putInt(sampleRate * 2)
            .putShort(2).putShort(16)
        header.put("data".toByteArray()).putInt(0xFFFFFFFF.toInt())
        return header.array()
    }

    private fun finiteWavHeader(sampleRate: Int, dataSize: Int): ByteArray {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(36 + dataSize)
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1)
            .putInt(sampleRate).putInt(sampleRate * 2)
            .putShort(2).putShort(16)
        header.put("data".toByteArray()).putInt(dataSize)
        return header.array()
    }

    private fun floatToPcm16(samples: FloatArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) {
            buf.putShort((s.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort())
        }
        return out
    }

    private data class PlayResult(
        val finished: Boolean,
        val error: PlaybackException?,
        val firstPlayingAt: Long,
        val states: List<Int>,
    )

    private fun play(input: PipedInputStream): PlayResult {
        val uri = Uri.parse("piper-stream://spike")
        val done = CountDownLatch(1)
        var error: PlaybackException? = null
        var player: ExoPlayer? = null
        val start = SystemClock.elapsedRealtime()
        var firstPlayingAt = -1L
        val states = mutableListOf<Int>()

        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val p = ExoPlayer.Builder(context).build()
            player = p
            p.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isPlaying && firstPlayingAt < 0) {
                        firstPlayingAt = SystemClock.elapsedRealtime() - start
                        Log.i(tag, "firstPlaying at=${firstPlayingAt}ms")
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    states += playbackState
                    Log.i(tag, "playbackState=$playbackState")
                    if (playbackState == Player.STATE_ENDED) {
                        done.countDown()
                    }
                }

                override fun onPlayerError(e: PlaybackException) {
                    error = e
                    Log.e(tag, "player error: ${e.errorCodeName}", e)
                    done.countDown()
                }
            })
            val dataSourceFactory = DataSource.Factory { PipedDataSource(input, uri) }
            val mediaSource = ProgressiveMediaSource.Factory(dataSourceFactory, WavExtractor.FACTORY)
                .createMediaSource(MediaItem.fromUri(uri))
            p.setMediaSource(mediaSource)
            p.prepare()
            p.play()
        }

        val finished = done.await(60, TimeUnit.SECONDS)
        Log.i(tag, "play finished=$finished error=$error firstPlaying=${firstPlayingAt}ms states=$states")

        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            player?.release()
        }
        runCatching { input.close() }
        return PlayResult(finished, error, firstPlayingAt, states)
    }

    @Test
    fun exoPlayerPlaysGrowingWav() {
        val engine = PiperEngine(context, PiperModelManager.MODELS.first().key)
        try {
            val sampleRate = engine.sampleRate()
            val text = "你好，世界。今天天气不错。"
            val pipedOut = PipedOutputStream()
            val pipedIn = PipedInputStream(pipedOut, 64 * 1024)

            val producer = thread(name = "piper-spike-producer") {
                try {
                    pipedOut.write(unknownLengthWavHeader(sampleRate))
                    pipedOut.flush()
                    val callback = StreamingCallback { chunk ->
                        pipedOut.write(floatToPcm16(chunk))
                        pipedOut.flush()
                        1
                    }
                    engine.synthesizeWithCallback(text, 1f, callback)
                    Log.i(tag, "growing producer done callbacks=${callback.calls}")
                } catch (e: Throwable) {
                    Log.e(tag, "growing producer failed: ${e.localizedMessage}", e)
                } finally {
                    runCatching { pipedOut.close() }
                }
            }

            val result = play(pipedIn)
            producer.join(2000)
            assertTrue("growing playback did not finish within 60s", result.finished)
            assertNull("ExoPlayer error: ${result.error}", result.error)
        } finally {
            engine.close()
        }
    }

    @Test
    fun exoPlayerPlaysFiniteWav() {
        val engine = PiperEngine(context, PiperModelManager.MODELS.first().key)
        try {
            val sampleRate = engine.sampleRate()
            val text = "你好，世界。今天天气不错。"
            val pcm = floatToPcm16(engine.synthesize(text, 1f))
            val pipedOut = PipedOutputStream()
            val pipedIn = PipedInputStream(pipedOut, 64 * 1024)

            val producer = thread(name = "piper-spike-finite-producer") {
                try {
                    pipedOut.write(finiteWavHeader(sampleRate, pcm.size))
                    pipedOut.write(pcm)
                    pipedOut.flush()
                } catch (e: Throwable) {
                    Log.e(tag, "finite producer failed: ${e.localizedMessage}", e)
                } finally {
                    runCatching { pipedOut.close() }
                }
            }

            val result = play(pipedIn)
            producer.join(2000)
            assertTrue("finite playback did not finish within 60s", result.finished)
            assertNull("ExoPlayer error: ${result.error}", result.error)
        } finally {
            engine.close()
        }
    }
}
