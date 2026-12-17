package io.legado.app.help.readaloud.playback

import io.legado.app.domain.model.readaloud.SpeechRoleType

/**
 * Piper 缓存文件名里的 sourceKey。
 *
 * 韵律层会按角色/情绪微调语速与停顿，因此这些维度必须进入缓存键，
 * 否则同一句话在不同角色/情绪下会错误复用旧音频。
 */
object PiperCacheKey {

    fun sourceKey(
        voiceId: String,
        revision: Long,
        speakerId: String,
        emotion: String,
        roleType: SpeechRoleType,
    ): String = "piper:$voiceId:$revision:$speakerId:" +
        "${PiperProsodyRenderer.VERSION}:$emotion:${roleType.storageValue}"
}
