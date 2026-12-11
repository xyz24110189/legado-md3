package io.legado.app.help.readaloud.playback

/**
 * 纯逻辑：在已缓存的引擎中挑选应被淘汰的 key。
 *
 * 规则：
 * - 只淘汰空闲引擎（[Snapshot.refCount] == 0）；
 * - 过载数量 = 总数 - maxTotal，按最后使用时间从旧到新淘汰；
 * - 若空闲引擎不足，则尽量淘汰能淘汰的，绝不触碰使用中的引擎。
 */
internal object EngineEvictionPolicy {

    data class Snapshot<K>(
        val key: K,
        val lastUsedAt: Long,
        val refCount: Int,
    )

    fun <K> keysToEvict(entries: List<Snapshot<K>>, maxTotal: Int): List<K> {
        val excess = entries.size - maxTotal
        if (excess <= 0) return emptyList()
        return entries
            .asSequence()
            .filter { it.refCount == 0 }
            .sortedBy { it.lastUsedAt }
            .take(excess)
            .map { it.key }
            .toList()
    }
}
