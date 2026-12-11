package io.legado.app.help.readaloud.playback

object PlaybackMediaTags {

    private const val PREFIX = "cue:"
    private const val SEP = ":chunk:"

    data class Tag(val cueIndex: Int, val chunkIndex: Int)

    fun format(cueIndex: Int, chunkIndex: Int): String = "$PREFIX$cueIndex$SEP$chunkIndex"

    fun parse(mediaId: String?): Tag? {
        val id = mediaId ?: return null
        if (!id.startsWith(PREFIX)) return null
        val body = id.substring(PREFIX.length)
        val idx = body.indexOf(SEP)
        if (idx <= 0) return null
        val cueIndex = body.substring(0, idx).toIntOrNull() ?: return null
        val chunkIndex = body.substring(idx + SEP.length).toIntOrNull() ?: return null
        if (cueIndex < 0 || chunkIndex < 0) return null
        return Tag(cueIndex, chunkIndex)
    }
}
