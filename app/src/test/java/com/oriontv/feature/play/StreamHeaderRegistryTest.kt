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
    fun `re-registering refreshes recency so active origin survives eviction`() {
        // 第 104 轮：旧实现是 FIFO——重登记已有源站不刷新顺序，正在看的台
        // 只要登记得早，之后凑满 64 个源站就被淘汰，分片请求头丢失被 CDN 拦。
        val registry = StreamHeaderRegistry(maxEntries = 2)
        registry.register("http://a.example.com/x.m3u8", mapOf("User-Agent" to "A"))
        registry.register("http://b.example.com/x.m3u8", mapOf("User-Agent" to "B"))
        registry.register("http://a.example.com/y.m3u8", mapOf("User-Agent" to "A2"))
        registry.register("http://c.example.com/x.m3u8", mapOf("User-Agent" to "C"))
        assertEquals(
            mapOf("User-Agent" to "A2"),
            registry.headersFor("http://a.example.com/seg.ts"),
        )
        assertTrue(registry.headersFor("http://b.example.com/seg.ts").isEmpty())
    }

    @Test
    fun `header hit refreshes recency so playing origin survives eviction`() {
        // 第 104 轮：分片请求命中也算访问——长播的台不该被后来登记的源站挤掉。
        val registry = StreamHeaderRegistry(maxEntries = 2)
        registry.register("http://a.example.com/x.m3u8", mapOf("User-Agent" to "A"))
        registry.register("http://b.example.com/x.m3u8", mapOf("User-Agent" to "B"))
        registry.headersFor("http://a.example.com/seg.ts")
        registry.register("http://c.example.com/x.m3u8", mapOf("User-Agent" to "C"))
        assertEquals(
            mapOf("User-Agent" to "A"),
            registry.headersFor("http://a.example.com/seg.ts"),
        )
        assertTrue(registry.headersFor("http://b.example.com/seg.ts").isEmpty())
    }

    @Test
    fun `origin key normalizes default port and trailing dot`() {
        // 第 104 轮：播放列表带显式默认端口/尾点、分片不带时是同一源站，
        // 旧实现键不同导致分片匹配不上请求头。
        assertEquals(
            StreamHeaderRegistry.originKey("http://cdn.example.com/a.m3u8"),
            StreamHeaderRegistry.originKey("http://cdn.example.com:80/a.m3u8"),
        )
        assertEquals(
            StreamHeaderRegistry.originKey("https://cdn.example.com/a.m3u8"),
            StreamHeaderRegistry.originKey("https://cdn.example.com.:443/a.m3u8"),
        )
        assertEquals(
            "http://[::1]",
            StreamHeaderRegistry.originKey("http://[::1]:80/a.m3u8"),
        )
        assertEquals(
            "http://cdn.example.com:8080",
            StreamHeaderRegistry.originKey("http://cdn.example.com.:8080/a.m3u8"),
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
