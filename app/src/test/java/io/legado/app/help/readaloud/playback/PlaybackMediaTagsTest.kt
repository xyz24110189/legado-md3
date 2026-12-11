package io.legado.app.help.readaloud.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackMediaTagsTest {

    @Test
    fun formatParseRoundTrip() {
        val id = PlaybackMediaTags.format(3, 7)
        assertEquals("cue:3:chunk:7", id)
        assertEquals(PlaybackMediaTags.Tag(3, 7), PlaybackMediaTags.parse(id))
    }

    @Test
    fun parseRejectsInvalid() {
        assertNull(PlaybackMediaTags.parse(null))
        assertNull(PlaybackMediaTags.parse(""))
        assertNull(PlaybackMediaTags.parse("x:1:chunk:2"))
        assertNull(PlaybackMediaTags.parse("cue:a:chunk:2"))
        assertNull(PlaybackMediaTags.parse("cue:1:chunk:b"))
        assertNull(PlaybackMediaTags.parse("cue:1"))
    }
}
