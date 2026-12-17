package com.oriontv.feature.live

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveCacheCodecTest {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val channels = listOf(
        M3uParser.Channel(
            id = "http://a/1.m3u8",
            name = "CCTV-1",
            logo = "http://a/1.png",
            group = "央视",
            tvgId = "cctv1",
            urls = listOf("http://a/1.m3u8", "http://a/1b.m3u8"),
        ),
        M3uParser.Channel(
            id = "http://a/5.m3u8",
            name = "CCTV-5",
            urls = listOf("http://a/5.m3u8"),
        ),
    )

    @Test
    fun `m3u cache round-trips channels including multi-line urls`() {
        val cache = M3uCache(ts = 123L, channels = channels)
        val encoded = LiveCacheCodec.encodeM3u(cache, json)
        assertTrue(encoded != null)
        val decoded = LiveCacheCodec.decodeM3u(encoded!!, json)
        assertEquals(123L, decoded?.ts)
        assertEquals(channels, decoded?.channels)
        // url 恒等于 urls[0]
        assertEquals("http://a/1.m3u8", decoded?.channels?.first()?.url)
    }

    @Test
    fun `m3u cache between 3MB and 5MB is now kept`() {
        // P2-10：拉取上限 5MB、缓存上限 3MB 不一致，3–5MB 的源每次重下、无离线；
        // 对齐到 5MB 后该区间可落盘，超 5MB 仍拒绝。
        val mid = channels + M3uParser.Channel(
            id = "http://a/mid.m3u8",
            name = "x".repeat(3 * 1024 * 1024 + 1),
            urls = listOf("http://a/mid.m3u8"),
        )
        assertTrue(LiveCacheCodec.encodeM3u(M3uCache(ts = 0L, channels = mid), json) != null)
        val huge = channels + M3uParser.Channel(
            id = "http://a/huge.m3u8",
            name = "x".repeat(5 * 1024 * 1024 + 1),
            urls = listOf("http://a/huge.m3u8"),
        )
        assertNull(LiveCacheCodec.encodeM3u(M3uCache(ts = 0L, channels = huge), json))
    }

    @Test
    fun `epg cache round-trips programmes`() {
        val data = EpgParser.EpgData(
            programmesByChannel = mapOf(
                "cctv1" to listOf(
                    EpgParser.Programme("cctv1", "新闻联播", 1000L, 2000L),
                    EpgParser.Programme("cctv1", "天气预报", 2000L, 3000L),
                ),
            ),
            channelNames = mapOf("cctv1" to "CCTV1"),
        )
        val encoded = LiveCacheCodec.encodeEpg(EpgCache(ts = 456L, data = data), json)
        assertTrue(encoded != null)
        val decoded = LiveCacheCodec.decodeEpg(encoded!!, json)
        assertEquals(456L, decoded?.ts)
        assertEquals(data, decoded?.data)
    }

    @Test
    fun `corrupt cache text decodes to null`() {
        assertNull(LiveCacheCodec.decodeM3u("{not json", json))
        assertNull(LiveCacheCodec.decodeEpg("", json))
    }

    @Test
    fun `decode drops channels with empty urls`() {
        // P2-13：urls:[] 脏缓存解码后滤掉该频道，不让 Channel.url 崩溃
        val dirty = """{"ts":1,"channels":[
            {"id":"http://a/1.m3u8","name":"CCTV-1","urls":["http://a/1.m3u8"]},
            {"id":"x","name":"Dirty","urls":[]}
        ]}"""
        val decoded = LiveCacheCodec.decodeM3u(dirty, json)
        assertEquals(listOf("CCTV-1"), decoded?.channels?.map { it.name })
    }

    @Test
    fun `old cache without urlHeaders decodes and new headers round-trip`() {
        // 第 92 轮：旧版缓存 JSON 没有 urlHeaders 字段，解码取默认空列表；
        // 带头的频道落盘再读回，头不丢。
        val old = """{"ts":1,"channels":[
            {"id":"http://a/1.m3u8","name":"CCTV-1","urls":["http://a/1.m3u8"]}
        ]}"""
        val decodedOld = LiveCacheCodec.decodeM3u(old, json)
        assertEquals("CCTV-1", decodedOld?.channels?.first()?.name)
        assertTrue(decodedOld!!.channels.first().headersAt(0).isEmpty())

        val withHeaders = listOf(
            M3uParser.Channel(
                id = "http://a/1.m3u8",
                name = "CCTV-1",
                urls = listOf("http://a/1.m3u8"),
                urlHeaders = listOf(mapOf("User-Agent" to "UA")),
            ),
        )
        val encoded = LiveCacheCodec.encodeM3u(M3uCache(ts = 2L, channels = withHeaders), json)
        val decoded = LiveCacheCodec.decodeM3u(encoded!!, json)
        assertEquals(withHeaders, decoded?.channels)
    }

    @Test
    fun `capped cache read rejects oversized and missing files`() {
        // 第 97 轮：读侧封顶——超上限/不存在按无缓存，不整份读进内存。
        val dir = java.nio.file.Files.createTempDirectory("oriontv-capped-read-test").toFile()
        try {
            val small = java.io.File(dir, "small.json").apply { writeText("{}") }
            assertEquals("{}", readCacheTextCapped(small, maxBytes = 10))
            val big = java.io.File(dir, "big.json").apply { writeText("x".repeat(100)) }
            assertNull(readCacheTextCapped(big, maxBytes = 10))
            assertNull(readCacheTextCapped(java.io.File(dir, "missing.json"), maxBytes = 10))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `decoded m3u cache channels are capped at parse limit`() {
        // 第 97 轮：缓存解码频道数与解析上限同口径。
        val many = (1..M3uParser.MAX_CHANNELS + 5).map { i ->
            M3uParser.Channel(id = "http://a/$i", name = "C$i", urls = listOf("http://a/$i"))
        }
        val encoded = LiveCacheCodec.encodeM3u(M3uCache(ts = 0L, channels = many), json)
        val decoded = LiveCacheCodec.decodeM3u(encoded!!, json)
        assertEquals(M3uParser.MAX_CHANNELS, decoded?.channels?.size)
    }

    @Test
    fun `decoded epg cache programmes are capped at parse limit`() {
        // 三轮闭环 R1：EPG 缓存解码与解析上限同口径（M3U 第 97 轮已封）。
        val perChannel = EpgParser.MAX_PROGRAMMES / 2 + 10
        val data = EpgParser.EpgData(
            programmesByChannel = mapOf(
                "a" to (1..perChannel).map { EpgParser.Programme("a", "P$it", it * 2L, it * 2L + 1) },
                "b" to (1..perChannel).map { EpgParser.Programme("b", "P$it", it * 2L, it * 2L + 1) },
                "c" to listOf(EpgParser.Programme("c", "尾台", 1L, 2L)),
            ),
            channelNames = mapOf("a" to "A台", "b" to "B台", "c" to "C台"),
        )
        val encoded = LiveCacheCodec.encodeEpg(EpgCache(ts = 0L, data = data), json)
        val decoded = LiveCacheCodec.decodeEpg(encoded!!, json)
        val total = decoded!!.data.programmesByChannel.values.sumOf { it.size }
        assertEquals(EpgParser.MAX_PROGRAMMES, total)
        // 被截空的尾台连台名一并去掉，不留无节目孤儿名
        assertTrue("c" !in decoded.data.programmesByChannel)
        assertTrue("c" !in decoded.data.channelNames)
    }

    @Test
    fun `encode capped utf8 boundary cases`() {
        // 三轮闭环 R1：字符数/字节数三区间——必超、必不超、中间精确量。
        assertNull(LiveCacheCodec.encodeCapped("x".repeat(11), maxBytes = 10))
        assertEquals("中文", LiveCacheCodec.encodeCapped("中文", maxBytes = 6))
        // 中间区间：2 个中文字符 = 6 字节，上限 5 必拒、上限 6 放行
        assertNull(LiveCacheCodec.encodeCapped("中文", maxBytes = 5))
        assertEquals("abc", LiveCacheCodec.encodeCapped("abc", maxBytes = 3))
    }

    @Test
    fun `prune removes stale m3u cache files but keeps current and others`() {
        // D-P2-14：换 m3u 地址后旧缓存文件不再永久残留。
        val dir = java.nio.file.Files.createTempDirectory("oriontv-prune-test").toFile()
        try {
            java.io.File(dir, "m3u_cache_aaa.json").writeText("{}")
            java.io.File(dir, "m3u_cache_bbb.json").writeText("{}")
            java.io.File(dir, "epg_cache.json").writeText("{}")
            java.io.File(dir, "other.txt").writeText("x")
            pruneStaleM3uCacheFiles(dir, keepFileName = "m3u_cache_aaa.json")
            assertTrue(java.io.File(dir, "m3u_cache_aaa.json").exists())
            assertTrue(!java.io.File(dir, "m3u_cache_bbb.json").exists())
            assertTrue(java.io.File(dir, "epg_cache.json").exists())
            assertTrue(java.io.File(dir, "other.txt").exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
