package io.legado.app.help.readaloud.playback

import io.legado.app.domain.model.readaloud.SpeechRoleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PiperCacheKeyTest {

    @Test
    fun `cache key includes prosody version emotion and role`() {
        val key = PiperCacheKey.sourceKey(
            voiceId = "piper-1",
            revision = 2,
            speakerId = "chaowen",
            emotion = "sad",
            roleType = SpeechRoleType.Character,
        )
        assertTrue(key.contains(PiperProsodyRenderer.VERSION))
        assertTrue(key.contains("sad"))
        assertTrue(key.contains(SpeechRoleType.Character.storageValue))
    }

    @Test
    fun `different emotion produces different cache key`() {
        val calm = PiperCacheKey.sourceKey("v", 1, "m", "calm", SpeechRoleType.Narrator)
        val angry = PiperCacheKey.sourceKey("v", 1, "m", "angry", SpeechRoleType.Narrator)
        assertNotEquals(calm, angry)
    }

    @Test
    fun `different role produces different cache key`() {
        val narrator = PiperCacheKey.sourceKey("v", 1, "m", "neutral", SpeechRoleType.Narrator)
        val thought = PiperCacheKey.sourceKey("v", 1, "m", "neutral", SpeechRoleType.Thought)
        assertNotEquals(narrator, thought)
    }

    @Test
    fun `same parameters are stable`() {
        val a = PiperCacheKey.sourceKey("v", 1, "m", "neutral", SpeechRoleType.Narrator)
        val b = PiperCacheKey.sourceKey("v", 1, "m", "neutral", SpeechRoleType.Narrator)
        assertEquals(a, b)
    }
}
