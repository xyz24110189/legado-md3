package io.legado.app.help.readaloud.playback

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.wav.WavExtractor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class PiperStreamingSynthesizerTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val tag = "PiperSpike"

    @Test
    fun streamingProducesChunksAndPlaysToEnd() {
        val text = "你好，世界。今天天气不错。"
        val modelKey = PiperModelManager.MODELS.first().key
        val chunkDir = File(context.cacheDir, "piper_stream_test_${System.nanoTime()}")
        val fullOutput = File(context.cacheDir, "piper_stream_test_full.wav")
        val chunks = mutableListOf<File>()
        val synthesizer = PiperTtsFileSynthesizer(context)
        val ok = kotlinx.coroutines.runBlocking {
            synthesizer.synthesizeStreaming(
                text = text,
                roleType = io.legado.app.domain.model.readaloud.SpeechRoleType.Unknown,
                emotion = "",
                baseSpeed = 1f,
                trailingSilenceMs = 0,
                modelKey = modelKey,
                chunkDir = chunkDir,
                fullOutput = fullOutput,
            ) { _, file -> chunks += file }
        }
        Log.i(tag, "chunks=${chunks.map { it.length() }} full=${fullOutput.length()} ok=$ok")
        assertTrue("synthesis ok", ok)
        assertTrue("chunks >= 2, was ${chunks.size}", chunks.size >= 2)
        chunks.forEach { assertTrue(it.length() > 44L) }
        assertTrue(fullOutput.length() > 44L)

        val done = CountDownLatch(1)
        var error: PlaybackException? = null
        val player = ExoPlayer.Builder(context).build()
        val items = chunks.map { file ->
            MediaItem.Builder().setUri(Uri.fromFile(file)).build()
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            player.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED) done.countDown()
                }

                override fun onPlayerError(e: PlaybackException) {
                    error = e
                    done.countDown()
                }
            })
            val factory = DataSource.Factory { FileDataSource() }
            val source = ProgressiveMediaSource.Factory(factory, WavExtractor.FACTORY)
                .createMediaSource(items.first())
            player.setMediaSource(source)
            player.prepare()
            player.play()
            repeat(items.size - 1) { player.addMediaItem(items[it + 1]) }
        }
        val finished = done.await(60, TimeUnit.SECONDS)
        Log.i(tag, "play finished=$finished error=$error at=${SystemClock.elapsedRealtime()}")
        InstrumentationRegistry.getInstrumentation().runOnMainSync { player.release() }
        assertTrue("playback did not finish", finished)
        assertNull("playback error", error)
        chunkDir.deleteRecursively()
        fullOutput.delete()
    }
}
