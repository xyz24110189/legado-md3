package io.legado.app.help.readaloud.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PiperProviderPolicyTest {

    @Test
    fun `nnapi first when enabled on a real device`() {
        assertEquals(
            listOf("nnapi", "xnnpack", "cpu"),
            PiperProviderPolicy.candidates(nnapiEnabled = true, isEmulator = false, bad = emptySet()),
        )
    }

    @Test
    fun `nnapi skipped when disabled`() {
        assertEquals(
            listOf("xnnpack", "cpu"),
            PiperProviderPolicy.candidates(nnapiEnabled = false, isEmulator = false, bad = emptySet()),
        )
    }

    @Test
    fun `nnapi skipped on emulator even when enabled`() {
        assertEquals(
            listOf("xnnpack", "cpu"),
            PiperProviderPolicy.candidates(nnapiEnabled = true, isEmulator = true, bad = emptySet()),
        )
    }

    @Test
    fun `bad providers are skipped`() {
        assertEquals(
            listOf("cpu"),
            PiperProviderPolicy.candidates(
                nnapiEnabled = true,
                isEmulator = false,
                bad = setOf("nnapi", "xnnpack"),
            ),
        )
    }

    @Test
    fun `all providers bad yields empty so caller must fail fast`() {
        val result = PiperProviderPolicy.candidates(
            nnapiEnabled = true,
            isEmulator = false,
            bad = setOf("nnapi", "xnnpack", "cpu"),
        )
        assertTrue("空列表表示不能再尝试原生初始化", result.isEmpty())
    }
}
