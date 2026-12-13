package com.oriontv.feature.play

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamHeaderRegistryTest {

    @Test
    fun `headers match segment requests on the same origin`() {
        // 第 92 轮：登记的是播放列表地址，分片地址不同但同源站也要带上头。
        val registry = StreamHeaderRegistry()
        registry.register(
            "http://cdn.example.com/live/cctv1.m3u8",
            mapOf("User-Agent" to "UA", "Referer" to "https://example.com/"),
        )
        assertEquals(
            mapOf("User-Agent" to "UA", "Referer" to "https://example.com/"),
            registry.headersFor("http://cdn.example.com/live/seg-001.ts"),
        )
        assertTrue(registry.headersFor("http://other.example.com/seg.ts").isEmpty())
        assertTrue(registry.headersFor("https://cdn.example.com/seg.ts").isEmpty())
    }

    @Test
    fun `empty headers clear the registration`() {
        val registry = StreamHeaderRegistry()
        registry.register("http://cdn.example.com/a.m3u8", mapOf("User-Agent" to "UA"))
        registry.register("http://cdn.example.com/b.m3u8", emptyMap())
        assertTrue(registry.headersFor("http://cdn.example.com/a.m3u8").isEmpty())
    }

    @Test
    fun `registry evicts oldest beyond cap`() {
        val registry = StreamHeaderRegistry(maxEntries = 2)
        registry.register("http://a.example.com/x.m3u8", mapOf("User-Agent" to "A"))
        registry.register("http://b.example.com/x.m3u8", mapOf("User-Agent" to "B"))
        registry.register("http://c.example.com/x.m3u8", mapOf("User-Agent" to "C"))
        assertTrue(registry.headersFor("http://a.example.com/x.m3u8").isEmpty())
        assertEquals(
            mapOf("User-Agent" to "C"),
            registry.headersFor("http://c.example.com/x.m3u8"),
        )
    }

    @Test
    fun `origin key normalizes and rejects non-http`() {
        assertEquals(
            "http://cdn.example.com:8080",
            StreamHeaderRegistry.originKey("HTTP://CDN.Example.com:8080/a.m3u8?x=1"),
        )
        assertEquals(
            "https://cdn.example.com",
            StreamHeaderRegistry.originKey("https://user@cdn.example.com/a.m3u8"),
        )
        assertNull(StreamHeaderRegistry.originKey("rtmp://cdn.example.com/live"))
        assertNull(StreamHeaderRegistry.originKey("not a url"))
        assertNull(StreamHeaderRegistry.originKey("/relative/path.m3u8"))
    }
}
