package io.legado.app.help.readaloud.playback

import kotlinx.coroutines.CompletableDeferred

/**
 * Piper 合成闸门：暂停朗读时关闭，恢复/重新播放时打开。
 *
 * 等待中的合成协程挂在 [CompletableDeferred] 上，不轮询、不占 CPU；
 * 关闭期间 Piper 不发起新的推理。
 */
class PiperSynthesisGate {

    private val lock = Any()
    private var open = true
    private var waiter: CompletableDeferred<Unit>? = null

    val isOpen: Boolean
        get() = synchronized(lock) { open }

    fun open() {
        val pending = synchronized(lock) {
            open = true
            waiter.also { waiter = null }
        }
        pending?.complete(Unit)
    }

    fun close() {
        synchronized(lock) {
            open = false
            val current = waiter
            if (current == null || current.isCompleted) {
                waiter = CompletableDeferred()
            }
        }
    }

    suspend fun awaitOpen() {
        while (true) {
            val pending = synchronized(lock) {
                if (open) {
                    null
                } else {
                    val current = waiter
                    if (current == null || current.isCompleted) {
                        CompletableDeferred<Unit>().also { waiter = it }
                    } else {
                        current
                    }
                }
            } ?: return
            pending.await()
        }
    }
}
