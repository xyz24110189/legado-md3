package io.legado.app.help.readaloud.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PiperModelManagerTest {

    @Test
    fun `threads never exceed half of the cores`() {
        assertEquals(4, PiperModelManager.numThreadsFor(cap = 4, cores = 8))
        assertEquals(3, PiperModelManager.numThreadsFor(cap = 4, cores = 6))
        assertEquals(2, PiperModelManager.numThreadsFor(cap = 4, cores = 2))
        assertEquals(2, PiperModelManager.numThreadsFor(cap = 1, cores = 16))
    }

    @Test
    fun `unknown model falls back to the default cap`() {
        assertTrue(PiperModelManager.numThreadsOf("not-a-model") >= 2)
    }
}
