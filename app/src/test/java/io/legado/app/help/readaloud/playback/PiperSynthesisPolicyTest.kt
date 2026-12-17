package io.legado.app.help.readaloud.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PiperSynthesisPolicyTest {

    @Test
    fun `piper caps pre-download to one chapter`() {
        assertEquals(1, PiperSynthesisPolicy.preDownloadChapters(isPiper = true, configured = 10))
        assertEquals(1, PiperSynthesisPolicy.preDownloadChapters(isPiper = true, configured = 3))
        assertEquals(0, PiperSynthesisPolicy.preDownloadChapters(isPiper = true, configured = 0))
    }

    @Test
    fun `non-piper keeps configured pre-download count`() {
        assertEquals(10, PiperSynthesisPolicy.preDownloadChapters(isPiper = false, configured = 10))
        assertEquals(0, PiperSynthesisPolicy.preDownloadChapters(isPiper = false, configured = 0))
    }

    @Test
    fun `piper pre-synthesis concurrency is one`() {
        assertEquals(1, PiperSynthesisPolicy.preSynthesisConcurrency(isPiper = true, configured = 3))
        assertEquals(1, PiperSynthesisPolicy.preSynthesisConcurrency(isPiper = true, configured = 8))
    }

    @Test
    fun `non-piper pre-synthesis concurrency keeps configured value`() {
        assertEquals(3, PiperSynthesisPolicy.preSynthesisConcurrency(isPiper = false, configured = 3))
        assertEquals(1, PiperSynthesisPolicy.preSynthesisConcurrency(isPiper = false, configured = 0))
        assertEquals(8, PiperSynthesisPolicy.preSynthesisConcurrency(isPiper = false, configured = 99))
    }

    @Test
    fun `piper current chapter lookahead is bounded`() {
        val lookahead = PiperSynthesisPolicy.currentChapterLookahead(isPiper = true)
        assertTrue(lookahead in 3..4)
    }

    @Test
    fun `non-piper current chapter lookahead is unbounded`() {
        assertEquals(Int.MAX_VALUE, PiperSynthesisPolicy.currentChapterLookahead(isPiper = false))
    }
}
