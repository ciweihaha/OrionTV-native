package com.oriontv.feature.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateServiceTest {

    @Test
    fun `download url is built from version`() {
        assertEquals(
            "https://dl.ciweihaha.dpdns.org/orionTV.2.0.0.apk?v=2.0.0",
            UpdateService.downloadUrl("2.0.0"),
        )
        assertEquals(
            "https://dl.ciweihaha.dpdns.org/orionTV.2.0.0.apk.sha256?v=2.0.0",
            UpdateService.sha256Url("2.0.0"),
        )
    }

    @Test
    fun `github fallback urls point at release assets`() {
        // 第 93 轮：dl 域名过期后的回落地址与 Release 资产名一一对应。
        assertEquals(
            "https://github.com/ciweihaha/OrionTV-native/releases/download/v2.0.35/orionTV.2.0.35.apk",
            UpdateService.githubDownloadUrl("2.0.35"),
        )
        assertEquals(
            "https://github.com/ciweihaha/OrionTV-native/releases/download/v2.0.35/orionTV.2.0.35.apk.sha256",
            UpdateService.githubSha256Url("2.0.35"),
        )
    }

    @Test
    fun `mirror fallback urls wrap github release assets`() {
        // 第 96 轮：ghfast 国内镜像回落，地址就是镜像前缀 + Release 资产。
        assertEquals(
            "https://ghfast.top/https://github.com/ciweihaha/OrionTV-native/releases/download/v2.0.39/orionTV.2.0.39.apk",
            UpdateService.mirrorDownloadUrl("2.0.39"),
        )
        assertEquals(
            "https://ghfast.top/https://github.com/ciweihaha/OrionTV-native/releases/download/v2.0.39/orionTV.2.0.39.apk.sha256",
            UpdateService.mirrorSha256Url("2.0.39"),
        )
    }

    @Test
    fun `sha256 file parses both formats`() {
        assertEquals(
            "abc123",
            UpdateService.parseSha256File("abc123  orionTV.2.0.0.apk"),
        )
        assertEquals("abc123", UpdateService.parseSha256File("abc123"))
        assertEquals("abc123", UpdateService.parseSha256File("  abc123\n"))
        assertNull(UpdateService.parseSha256File(""))
        assertNull(UpdateService.parseSha256File("   "))
    }

    @Test
    fun `sha256 file strips BOM`() {
        assertEquals("abc123", UpdateService.parseSha256File("\uFEFFabc123  orionTV.2.0.0.apk"))
        assertEquals("abc123", UpdateService.parseSha256File("\uFEFFabc123"))
    }

    @Test
    fun `sha256 hex is stable`() {
        val hex = UpdateService.sha256Hex("hello".toByteArray())
        assertEquals("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824", hex)
    }
}
