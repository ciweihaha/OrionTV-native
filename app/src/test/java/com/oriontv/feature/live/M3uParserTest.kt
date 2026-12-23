package com.oriontv.feature.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class M3uParserTest {

    private val sample = """
        #EXTM3U
        #EXTINF:-1 tvg-id="cctv1" tvg-logo="http://example.com/cctv1.png" group-title="央视",CCTV1
        http://example.com/cctv1.m3u8
        #EXTINF:-1 tvg-id="cctv1" group-title="央视",CCTV1
        http://example.com/cctv1-backup.m3u8
        #EXTINF:-1 tvg-id="gdws" group-title="卫视",广东卫视
        http://example.com/gdws.m3u8
        #EXTINF:-1 tvg-id="cctv1" group-title="央视",CCTV1
        http://example.com/cctv1.m3u8
    """.trimIndent()

    @Test
    fun `parses channels with attrs`() {
        val channels = M3uParser.parse(sample)
        assertEquals(2, channels.size)
        val cctv1 = channels.first { it.name == "CCTV1" }
        assertEquals("cctv1", cctv1.tvgId)
        assertEquals("http://example.com/cctv1.png", cctv1.logo)
        assertEquals("央视", cctv1.group)
        // 同名频道合并多线路，url 恒等于 urls[0]
        assertEquals(listOf("http://example.com/cctv1.m3u8", "http://example.com/cctv1-backup.m3u8"), cctv1.urls)
        assertEquals("http://example.com/cctv1.m3u8", cctv1.url)
    }

    @Test
    fun `same name different case merges into one channel`() {
        // D-P2-5：合并按名字大小写不敏感，与 EPG 的大小写不敏感匹配一致；
        // CCTV1 与 cctv1 是同一台，首条的显示名保留。
        val content = """
            #EXTM3U
            #EXTINF:-1 tvg-id="cctv1",CCTV1
            http://example.com/cctv1-a.m3u8
            #EXTINF:-1 tvg-id="cctv1",cctv1
            http://example.com/cctv1-b.m3u8
        """.trimIndent()
        val channels = M3uParser.parse(content)
        assertEquals(1, channels.size)
        assertEquals("CCTV1", channels[0].name)
        assertEquals(
            listOf("http://example.com/cctv1-a.m3u8", "http://example.com/cctv1-b.m3u8"),
            channels[0].urls,
        )
    }

    @Test
    fun `three same-name lines merge without crashing`() {
        // P0-1：旧实现第 3 条同名线路 indexOf 返回 -1，IndexOutOfBoundsException 整表失败
        val content = """
            #EXTM3U
            #EXTINF:-1 tvg-id="cctv1",CCTV1
            http://example.com/cctv1-a.m3u8
            #EXTINF:-1 tvg-id="cctv1",CCTV1
            http://example.com/cctv1-b.m3u8
            #EXTINF:-1 tvg-id="cctv1",CCTV1
            http://example.com/cctv1-c.m3u8
            #EXTINF:-1 tvg-id="cctv1",CCTV1
            http://example.com/cctv1-d.m3u8
        """.trimIndent()
        val channels = M3uParser.parse(content)
        assertEquals(1, channels.size)
        assertEquals(
            listOf(
                "http://example.com/cctv1-a.m3u8",
                "http://example.com/cctv1-b.m3u8",
                "http://example.com/cctv1-c.m3u8",
                "http://example.com/cctv1-d.m3u8",
            ),
            channels[0].urls,
        )
        assertEquals("http://example.com/cctv1-a.m3u8", channels[0].url)
    }

    @Test
    fun `non hash non url line between extinf and url does not drop the channel`() {
        // A6-P2-6：#EXTINF 与地址间的非 #、非 URL 行（相对路径/脏行）曾让
        // 整条频道被丢掉；现在跳过该行继续找地址
        val content = """
            #EXTM3U
            #EXTINF:-1 tvg-id="cctv1" group-title="央视",CCTV1
            live/cctv1
            http://example.com/cctv1.m3u8
            #EXTINF:-1 tvg-id="cctv5",CCTV5
            http://example.com/cctv5.m3u8
        """.trimIndent()
        val channels = M3uParser.parse(content)
        assertEquals(listOf("CCTV1", "CCTV5"), channels.map { it.name })
        assertEquals("http://example.com/cctv1.m3u8", channels[0].url)
    }

    @Test
    fun `hash lines between extinf and url do not drop the channel`() {
        // P2-3：#EXTVLCOPT / #EXTGRP 夹在 #EXTINF 与流地址之间时频道曾被丢掉
        val content = """
            #EXTM3U
            #EXTINF:-1 tvg-id="cctv1" group-title="央视",CCTV1
            #EXTVLCOPT:network-caching=1000
            #EXTGRP:央视
            http://example.com/cctv1.m3u8
            #EXTINF:-1 tvg-id="cctv5",CCTV5
            http://example.com/cctv5.m3u8
        """.trimIndent()
        val channels = M3uParser.parse(content)
        assertEquals(listOf("CCTV1", "CCTV5"), channels.map { it.name })
        assertEquals("http://example.com/cctv1.m3u8", channels[0].url)
    }

    @Test
    fun `merge fills blank attrs from later lines`() {
        // P2-4：首条无 logo/group/tvgId 时用后条补齐，首条已有的不被覆盖
        val content = """
            #EXTM3U
            #EXTINF:-1,CCTV1
            http://example.com/cctv1-a.m3u8
            #EXTINF:-1 tvg-id="cctv1" tvg-logo="http://example.com/cctv1.png" group-title="央视",CCTV1
            http://example.com/cctv1-b.m3u8
            #EXTINF:-1 tvg-id="other" tvg-logo="http://example.com/other.png" group-title="其他",CCTV1
            http://example.com/cctv1-c.m3u8
        """.trimIndent()
        val channels = M3uParser.parse(content)
        assertEquals(1, channels.size)
        assertEquals("cctv1", channels[0].tvgId)
        assertEquals("http://example.com/cctv1.png", channels[0].logo)
        assertEquals("央视", channels[0].group)
        assertEquals(3, channels[0].urls.size)
    }

    @Test
    fun `empty urls channel url is empty string not crash`() {
        // P2-13：urls:[] 脏数据下 url 不再抛 NoSuchElementException
        val channel = M3uParser.Channel(id = "x", name = "X", urls = emptyList())
        assertEquals("", channel.url)
    }

    @Test
    fun `duplicate urls are dropped before merging`() {
        // 同一 URL 只留第一次出现：sample 里 CCTV1 的 cctv1.m3u8 出现两次，合并后只剩 3 条不重复地址
        val channels = M3uParser.parse(sample)
        val allUrls = channels.flatMap { it.urls }
        assertEquals(3, allUrls.size)
        assertEquals(allUrls.size, allUrls.distinct().size)
    }

    @Test
    fun `name is text after first comma outside quotes`() {
        // 逗号在双引号内时不算分隔
        val name = M3uParser.extractName("#EXTINF:-1 tvg-id=\"a,b\" group-title=\"x,y\",CCTV,1")
        assertEquals("CCTV,1", name)
    }

    @Test
    fun `missing name becomes Unknown and is not merged`() {
        val content = """
            #EXTM3U
            #EXTINF:-1 tvg-id="a",
            http://example.com/a.m3u8
            #EXTINF:-1 tvg-id="b",
            http://example.com/b.m3u8
        """.trimIndent()
        val channels = M3uParser.parse(content)
        assertEquals(2, channels.size)
        assertTrue(channels.all { it.name == "Unknown" })
    }

    @Test
    fun `channel without url does not swallow the next channel`() {
        // 上一个台缺流地址、紧跟下一个 #EXTINF：之前 i=j 会把下一个台整行跳过
        val content = """
            #EXTM3U
            #EXTINF:-1 tvg-id="a",ChannelA
            #EXTINF:-1 tvg-id="b",ChannelB
            http://example.com/b.m3u8
        """.trimIndent()
        val channels = M3uParser.parse(content)
        assertEquals(listOf("ChannelB"), channels.map { it.name })
    }

    @Test
    fun `non-extinf lines are ignored`() {
        assertTrue(M3uParser.parse("#EXTM3U\n").isEmpty())
        assertTrue(M3uParser.parse("").isEmpty())
    }

    @Test
    fun `channel count is capped at MAX_CHANNELS`() {
        // D7-P2-8：5MB 体上限之外再加频道数上限，超限截断（不静默丢数据，
        // 截断记 AppLog.w）；真实源远达不到该量级，正常解析不受影响。
        val count = M3uParser.MAX_CHANNELS + 1
        val content = buildString {
            append("#EXTM3U\n")
            repeat(count) { i ->
                append("#EXTINF:-1 tvg-id=\"ch$i\",Channel$i\n")
                append("http://example.com/ch$i.m3u8\n")
            }
        }
        val channels = M3uParser.parse(content)
        assertEquals(M3uParser.MAX_CHANNELS, channels.size)
        assertEquals("Channel0", channels.first().name)
        assertEquals("Channel${M3uParser.MAX_CHANNELS - 1}", channels.last().name)
    }

    @Test
    fun `lowercase extinf lines parse`() {
        // D8-P2-4：#EXTINF: 行头大小写不敏感——源文件用小写 #extinf: 时
        // 旧实现整份解析出 0 台、直播空态。
        val content = """
            #EXTM3U
            #extinf:-1 tvg-id="cctv1",CCTV1
            http://example.com/cctv1.m3u8
            #extinf:-1 tvg-id="cctv2",CCTV2
            http://example.com/cctv2.m3u8
        """.trimIndent()
        val channels = M3uParser.parse(content)
        assertEquals(listOf("CCTV1", "CCTV2"), channels.map { it.name })
    }

    @Test
    fun `mixed case extinf lines parse`() {
        // D8-P2-4 的另一半：大小写混用的行头同样识别，行内属性名不区分大小写。
        val content = """
            #EXTM3U
            #ExTiNf:-1 tvg-id="cctv1",CCTV1
            http://example.com/cctv1.m3u8
        """.trimIndent()
        val channels = M3uParser.parse(content)
        assertEquals(1, channels.size)
        assertEquals("CCTV1", channels[0].name)
        assertEquals("cctv1", channels[0].tvgId)
    }

    @Test
    fun `uppercase attr names parse`() {
        // S4 补完：属性名大小写不敏感——源写 TVG-LOGO/TVG-ID/GROUP-TITLE
        // 时旧 extractAttrs 原样取 key，attrs["tvg-logo"] 查不到，台标丢失。
        val content = """
            #EXTM3U
            #EXTINF:-1 TVG-ID="cctv1" TVG-LOGO="http://example.com/cctv1.png" GROUP-TITLE="央视",CCTV1
            http://example.com/cctv1.m3u8
            #extinf:-1 Tvg-Id="cctv2" Tvg-Logo="http://example.com/cctv2.png" Group-Title="卫视",CCTV2
            http://example.com/cctv2.m3u8
        """.trimIndent()
        val channels = M3uParser.parse(content)
        assertEquals(listOf("CCTV1", "CCTV2"), channels.map { it.name })
        assertEquals("cctv1", channels[0].tvgId)
        assertEquals("http://example.com/cctv1.png", channels[0].logo)
        assertEquals("央视", channels[0].group)
        assertEquals("cctv2", channels[1].tvgId)
        assertEquals("http://example.com/cctv2.png", channels[1].logo)
        assertEquals("卫视", channels[1].group)
    }

    @Test
    fun `lowercase channel without url does not swallow the next channel`() {
        // D8-P2-4 的内层循环同款：小写 #extinf 行缺地址时，下一台的地址
        // 不得被错认成上一台的——内层遇小写 #extinf 即停。
        val content = """
            #EXTM3U
            #extinf:-1 tvg-id="a",ChannelA
            #extinf:-1 tvg-id="b",ChannelB
            http://example.com/b.m3u8
        """.trimIndent()
        val channels = M3uParser.parse(content)
        assertEquals(listOf("ChannelB"), channels.map { it.name })
    }

    @Test
    fun `extvlcopt headers attach to the channel line`() {
        // 第 92 轮：#EXTVLCOPT 的 UA/Referer 不再被当普通 # 行丢掉。
        val content = """
            #EXTM3U
            #EXTINF:-1 tvg-id="a",ChannelA
            #EXTVLCOPT:http-user-agent=Mozilla/5.0 (TV)
            #EXTVLCOPT:http-referrer=https://example.com/
            #EXTVLCOPT:network-caching=1000
            http://cdn.example.com/a.m3u8
            #EXTINF:-1 tvg-id="b",ChannelB
            http://cdn.example.com/b.m3u8
        """.trimIndent()
        val channels = M3uParser.parse(content)
        assertEquals(2, channels.size)
        assertEquals(
            mapOf(
                "User-Agent" to "Mozilla/5.0 (TV)",
                "Referer" to "https://example.com/",
            ),
            channels[0].headersAt(0),
        )
        assertTrue(channels[1].headersAt(0).isEmpty())
    }

    @Test
    fun `pipe suffix headers are split off the url`() {
        // 第 92 轮：TVBox 系管道后缀——旧实现把整串当 URL 喂播放器必失败。
        val content = """
            #EXTM3U
            #EXTINF:-1,ChannelA
            http://cdn.example.com/a.m3u8|User-Agent=Mozilla%2F5.0&Referer=https%3A%2F%2Fexample.com%2F
        """.trimIndent()
        val channels = M3uParser.parse(content)
        assertEquals(1, channels.size)
        assertEquals("http://cdn.example.com/a.m3u8", channels[0].url)
        assertEquals(
            mapOf(
                "User-Agent" to "Mozilla/5.0",
                "Referer" to "https://example.com/",
            ),
            channels[0].headersAt(0),
        )
    }

    @Test
    fun `pipe without known headers keeps url untouched`() {
        // 管道后没有认得的头名时不误伤地址里合法的 |。
        val content = """
            #EXTM3U
            #EXTINF:-1,ChannelA
            http://cdn.example.com/a|b.m3u8
        """.trimIndent()
        val channels = M3uParser.parse(content)
        assertEquals("http://cdn.example.com/a|b.m3u8", channels[0].url)
        assertTrue(channels[0].headersAt(0).isEmpty())
    }

    @Test
    fun `merged lines keep parallel headers`() {
        // 同名合并多线路时请求头与 urls 平行对齐，不串线。
        val content = """
            #EXTM3U
            #EXTINF:-1,CCTV1
            http://a.example.com/1.m3u8|User-Agent=UA-A
            #EXTINF:-1,CCTV1
            #EXTVLCOPT:http-referer=https://ref.example.com/
            http://b.example.com/1.m3u8
            #EXTINF:-1,CCTV1
            http://c.example.com/1.m3u8
        """.trimIndent()
        val channels = M3uParser.parse(content)
        assertEquals(1, channels.size)
        assertEquals(3, channels[0].urls.size)
        assertEquals(mapOf("User-Agent" to "UA-A"), channels[0].headersAt(0))
        assertEquals(
            mapOf("Referer" to "https://ref.example.com/"),
            channels[0].headersAt(1),
        )
        assertTrue(channels[0].headersAt(2).isEmpty())
        assertEquals(
            mapOf("User-Agent" to "UA-A"),
            channels[0].headersFor("http://a.example.com/1.m3u8"),
        )
    }

    @Test
    fun `channel name cannot inject or overwrite extinf attributes`() {
        // 第105轮：属性只认台名逗号之前——台名里写 tvg-logo="..." 原来会
        // 覆盖真台标/分组，脏源可借台名串改频道元数据。
        val content = """
            #EXTM3U
            #EXTINF:-1 tvg-logo="http://img.example.com/real.png" group-title="Real",News tvg-logo="http://evil.example.com/x.png" group-title="Fake"
            http://cdn.example.com/a.m3u8
        """.trimIndent()
        val channels = M3uParser.parse(content)
        assertEquals(1, channels.size)
        assertEquals("http://img.example.com/real.png", channels[0].logo)
        assertEquals("Real", channels[0].group)
    }

    @Test
    fun `pipe header percent decoding preserves plus sign`() {
        // 第105轮：管道头是百分号编码不是表单编码，URLDecoder 会把
        // UA/Referer 里的 + 误解成空格，CDN 按头校验时对不上。
        val content = """
            #EXTM3U
            #EXTINF:-1,ChannelA
            http://cdn.example.com/a.m3u8|User-Agent=My+TV%20Box&Referer=https://example.com/a+b
        """.trimIndent()
        val channels = M3uParser.parse(content)
        assertEquals(
            mapOf(
                "User-Agent" to "My+TV Box",
                "Referer" to "https://example.com/a+b",
            ),
            channels[0].headersAt(0),
        )
    }
}
