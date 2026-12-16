package com.oriontv.data.local

import org.junit.Assert.assertEquals
import org.junit.Test

/** 第 95 轮域名迁移：已存旧域名地址读出时改写新域名，其他地址不动。 */
class LegacyDomainMigrationTest {
    @Test
    fun `旧域名子域名地址改写到新域名`() {
        assertEquals(
            "https://live.ciweihaha.dpdns.org/live.m3u",
            SettingsDataStore.migrateLegacyDomain("https://live.ciweihaha.win/live.m3u"),
        )
        assertEquals(
            "https://movie.ciweihaha.dpdns.org",
            SettingsDataStore.migrateLegacyDomain("https://movie.ciweihaha.win"),
        )
    }

    @Test
    fun `直播收藏与上次频道JSON里的旧域名一并改写`() {
        // 第 95 轮：收藏/上次频道存的是频道播放地址 JSON，旧域名死链须改写。
        assertEquals(
            """[{"url":"https://live.ciweihaha.dpdns.org/ysp/cctv1.m3u8","name":"CCTV-1"}]""",
            SettingsDataStore.migrateLegacyDomain(
                """[{"url":"https://live.ciweihaha.win/ysp/cctv1.m3u8","name":"CCTV-1"}]""",
            ),
        )
        assertEquals(
            """{"url":"https://live.ciweihaha.dpdns.org/ysp/cctv5.m3u8","name":"CCTV-5"}""",
            SettingsDataStore.migrateLegacyDomain(
                """{"url":"https://live.ciweihaha.win/ysp/cctv5.m3u8","name":"CCTV-5"}""",
            ),
        )
    }

    @Test
    fun `仿冒主机与路径里的旧域名不动`() {
        // 只改主机名：ciweihaha.win.evil.com 仍是别人的站，不能改成
        // 看着像自家的 ciweihaha.dpdns.org.evil.com；路径/参数里出现
        // 旧域名也不动。
        assertEquals(
            "https://ciweihaha.win.evil.com/live.m3u",
            SettingsDataStore.migrateLegacyDomain("https://ciweihaha.win.evil.com/live.m3u"),
        )
        assertEquals(
            "https://evilciweihaha.win/live.m3u",
            SettingsDataStore.migrateLegacyDomain("https://evilciweihaha.win/live.m3u"),
        )
        assertEquals(
            "https://example.com/.ciweihaha.win/live.m3u?u=//ciweihaha.win",
            SettingsDataStore.migrateLegacyDomain(
                "https://example.com/.ciweihaha.win/live.m3u?u=//ciweihaha.win",
            ),
        )
    }

    @Test
    fun `端口保留且JSON里多个旧域名地址全部改写`() {
        assertEquals(
            "https://live.ciweihaha.dpdns.org:8443/live.m3u",
            SettingsDataStore.migrateLegacyDomain("https://live.ciweihaha.win:8443/live.m3u"),
        )
        assertEquals(
            """[{"url":"https://live.ciweihaha.dpdns.org/a.m3u8"},{"url":"https://ysp.ciweihaha.dpdns.org/b.m3u8"}]""",
            SettingsDataStore.migrateLegacyDomain(
                """[{"url":"https://live.ciweihaha.win/a.m3u8"},{"url":"https://ysp.ciweihaha.win/b.m3u8"}]""",
            ),
        )
    }

    @Test
    fun `新域名与用户自己的地址原样返回`() {
        assertEquals(
            "https://live.ciweihaha.dpdns.org/live.m3u",
            SettingsDataStore.migrateLegacyDomain("https://live.ciweihaha.dpdns.org/live.m3u"),
        )
        assertEquals(
            "https://example.com/live.m3u",
            SettingsDataStore.migrateLegacyDomain("https://example.com/live.m3u"),
        )
        assertEquals("", SettingsDataStore.migrateLegacyDomain(""))
    }
}
