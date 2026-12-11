package io.legado.app.help.readaloud.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class EngineEvictionPolicyTest {

    private fun snap(key: String, used: Long, ref: Int = 0) =
        EngineEvictionPolicy.Snapshot(key = key, lastUsedAt = used, refCount = ref)

    @Test
    fun `no eviction when within limit`() {
        val result = EngineEvictionPolicy.keysToEvict(
            entries = listOf(snap("a", 1), snap("b", 2)),
            maxTotal = 2,
        )
        assertEquals(emptyList<String>(), result)
    }

    @Test
    fun `evicts oldest idle when over limit`() {
        val result = EngineEvictionPolicy.keysToEvict(
            entries = listOf(snap("old", 1), snap("mid", 2), snap("new", 3)),
            maxTotal = 2,
        )
        assertEquals(listOf("old"), result)
    }

    @Test
    fun `never evicts in-use engines`() {
        val result = EngineEvictionPolicy.keysToEvict(
            entries = listOf(
                snap("active", 1, ref = 1),
                snap("idleOld", 2),
                snap("idleNew", 3),
            ),
            maxTotal = 2,
        )
        assertEquals(listOf("idleOld"), result)
    }

    @Test
    fun `cannot evict when all are in use`() {
        val result = EngineEvictionPolicy.keysToEvict(
            entries = listOf(snap("a", 1, ref = 1), snap("b", 2, ref = 1)),
            maxTotal = 1,
        )
        assertEquals(emptyList<String>(), result)
    }

    @Test
    fun `maxTotal zero evicts all idle`() {
        val result = EngineEvictionPolicy.keysToEvict(
            entries = listOf(snap("a", 1), snap("b", 2)),
            maxTotal = 0,
        )
        assertEquals(listOf("a", "b"), result)
    }
}
