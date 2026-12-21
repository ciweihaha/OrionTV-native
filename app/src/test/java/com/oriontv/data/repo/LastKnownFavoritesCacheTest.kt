package com.oriontv.data.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** LastKnownFavoritesCache 测试（第 103 轮：无上限单例 map 改真 LRU 封顶）。 */
class LastKnownFavoritesCacheTest {

    @Test
    fun `evicts least recently used beyond cap`() {
        val cache = LastKnownFavoritesCache(maxEntries = 3)
        cache.put("a", true)
        cache.put("b", false)
        cache.put("c", true)
        // 兜底命中算访问：a 刷新后，最久未用的是 b。
        assertEquals(true, cache.get("a"))
        cache.put("d", false)
        assertEquals(3, cache.size())
        assertNull(cache.get("b"))
        assertEquals(true, cache.get("a"))
        assertEquals(true, cache.get("c"))
        assertEquals(false, cache.get("d"))
    }

    @Test
    fun `replaceAll marks absent known keys false and present keys true`() {
        val cache = LastKnownFavoritesCache(maxEntries = 10)
        cache.put("gone", true)
        cache.put("kept", false)
        cache.replaceAll(setOf("kept", "new"))
        // 已在别端取消的不得再报旧 true；整表里的记 true（含此前未查过的）。
        assertEquals(false, cache.get("gone"))
        assertEquals(true, cache.get("kept"))
        assertEquals(true, cache.get("new"))
        assertNull(cache.get("never-queried"))
    }

    @Test
    fun `replaceAll still respects cap`() {
        val cache = LastKnownFavoritesCache(maxEntries = 3)
        cache.replaceAll(setOf("a", "b", "c", "d", "e"))
        assertEquals(3, cache.size())
    }
}
