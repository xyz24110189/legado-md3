package io.legado.app.help.readaloud.playback

import io.legado.app.domain.model.readaloud.SpeechRoleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PiperProsodyRendererTest {

    @Test
    fun `splits on strong punctuation and keeps it`() {
        assertEquals(
            listOf("你好。", "再见！"),
            PiperProsodyRenderer.splitClauses("你好。再见！"),
        )
    }

    @Test
    fun `blank text yields no clauses`() {
        assertTrue(PiperProsodyRenderer.splitClauses("   ").isEmpty())
    }

    @Test
    fun `silence length depends on ending punctuation`() {
        assertEquals(300, PiperProsodyRenderer.silenceMsFor("你好。"))
        assertEquals(450, PiperProsodyRenderer.silenceMsFor("等等…"))
        assertEquals(250, PiperProsodyRenderer.silenceMsFor("好吧；"))
        assertEquals(120, PiperProsodyRenderer.silenceMsFor("嗯，"))
    }

    @Test
    fun `render concatenates clauses with inter-clause silence`() {
        val out = PiperProsodyRenderer.render(
            text = "一二。三四。",
            roleType = SpeechRoleType.Narrator,
            emotion = "",
            baseSpeed = 1f,
            sampleRate = 1000,
            trailingSilenceMs = 0,
            synthesize = { _, _ -> FloatArray(100) { 1f } },
        )
        // 2 个子句 × 100 + 1 段句间静音（300ms @1000Hz = 300）
        assertEquals(500, out.size)
    }

    @Test
    fun `render appends trailing silence`() {
        val out = PiperProsodyRenderer.render(
            text = "你好。",
            roleType = SpeechRoleType.Narrator,
            emotion = "",
            baseSpeed = 1f,
            sampleRate = 1000,
            trailingSilenceMs = 300,
            synthesize = { _, _ -> FloatArray(100) { 1f } },
        )
        assertEquals(400, out.size)
    }

    @Test
    fun `empty synthesis yields empty output`() {
        val out = PiperProsodyRenderer.render(
            text = "你好。",
            roleType = SpeechRoleType.Narrator,
            emotion = "",
            baseSpeed = 1f,
            sampleRate = 1000,
            trailingSilenceMs = 0,
            synthesize = { _, _ -> FloatArray(0) },
        )
        assertTrue(out.isEmpty())
    }

    @Test
    fun `speed varies by role and emotion`() {
        val base = PiperProsodyRenderer.speedFor("好。", SpeechRoleType.Narrator, "neutral", 1f)
        val character =
            PiperProsodyRenderer.speedFor("好。", SpeechRoleType.Character, "neutral", 1f)
        assertTrue(character > base)

        val sad = PiperProsodyRenderer.speedFor("好。", SpeechRoleType.Narrator, "sad", 1f)
        assertTrue(sad < base)
    }

    @Test
    fun `silence samples convert milliseconds`() {
        assertEquals(300, PiperProsodyRenderer.silenceSamples(300, 1000).size)
        assertEquals(0, PiperProsodyRenderer.silenceSamples(0, 1000).size)
    }

    @Test
    fun `long clause is split to at most 60 chars`() {
        val text = "一二三四五六七八九十".repeat(7) + "，结尾。"
        val clauses = PiperProsodyRenderer.splitClauses(text)
        assertTrue("clauses=$clauses", clauses.size >= 2)
        assertTrue("clauses=$clauses", clauses.all { it.length <= 60 })
    }

    @Test
    fun `shapeClauseAudio trims edge silence and applies fades`() {
        val input = FloatArray(500) + FloatArray(1000) { 1f } + FloatArray(500)
        val out = PiperProsodyRenderer.shapeClauseAudio(input, 1000)
        val keep = PiperProsodyRenderer.EDGE_KEEP_MS
        assertEquals(1000 + keep * 2, out.size)
        assertEquals(0f, out.first(), 1e-6f)
        assertEquals(1f, out[keep + PiperProsodyRenderer.FADE_MS + 1], 1e-6f)
        assertEquals(0f, out.last(), 1e-6f)
    }

    @Test
    fun `shapeClauseAudio drops all-silent input`() {
        val out = PiperProsodyRenderer.shapeClauseAudio(FloatArray(400), 1000)
        assertTrue(out.isEmpty())
    }

    @Test
    fun `shapeClauseAudio short clip keeps length and fades both edges`() {
        val out = PiperProsodyRenderer.shapeClauseAudio(FloatArray(4) { 1f }, 1000)
        assertEquals(4, out.size)
        assertEquals(0f, out[0], 1e-6f)
        assertEquals(0.5f, out[1], 1e-6f)
        assertEquals(0.5f, out[2], 1e-6f)
        assertEquals(0f, out[3], 1e-6f)
    }

    @Test
    fun `render shapes synthesized clause before concatenating`() {
        val out = PiperProsodyRenderer.render(
            text = "你好。",
            roleType = SpeechRoleType.Narrator,
            emotion = "",
            baseSpeed = 1f,
            sampleRate = 1000,
            trailingSilenceMs = 0,
            synthesize = { _, _ ->
                FloatArray(500) + FloatArray(1000) { 1f } + FloatArray(500)
            },
        )
        assertEquals(1000 + PiperProsodyRenderer.EDGE_KEEP_MS * 2, out.size)
    }
}
