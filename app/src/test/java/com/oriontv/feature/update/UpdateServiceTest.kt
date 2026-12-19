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
    fun `sha256 file parses both formats`() {
        assertEquals(
            "a".repeat(64),
            UpdateService.parseSha256File("${"a".repeat(64)}  orionTV.2.0.0.apk"),
        )
        assertEquals("a".repeat(64), UpdateService.parseSha256File("a".repeat(64)))
        assertEquals("a".repeat(64), UpdateService.parseSha256File("  ${"a".repeat(64)}\n"))
        assertNull(UpdateService.parseSha256File(""))
        assertNull(UpdateService.parseSha256File("   "))
        // 第 101 轮：出错页 HTML / 短串不是哈希，按拿不到处理走回落。
        assertNull(UpdateService.parseSha256File("<!DOCTYPE html>"))
        assertNull(UpdateService.parseSha256File("abc123"))
        assertNull(UpdateService.parseSha256File("g".repeat(64)))
    }

    @Test
    fun `sha256 file strips BOM`() {
        assertEquals("a".repeat(64), UpdateService.parseSha256File("\uFEFF${"a".repeat(64)}  orionTV.2.0.0.apk"))
        assertEquals("a".repeat(64), UpdateService.parseSha256File("\uFEFF${"a".repeat(64)}"))
    }

    @Test
    fun `sha256 hex is stable`() {
        val hex = UpdateService.sha256Hex("hello".toByteArray())
        assertEquals("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824", hex)
    }
}
