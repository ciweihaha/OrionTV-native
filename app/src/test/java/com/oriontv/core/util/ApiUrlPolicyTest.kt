package com.oriontv.core.util

import org.junit.Assert.assertEquals
import org.junit.Test

/** ApiUrlPolicy 测试（D-P2-8）：公网 http 提示，局域网/回环除外。 */
class ApiUrlPolicyTest {

    @Test
    fun `https is safe`() {
        assertEquals(ApiUrlPolicy.Check.Https, ApiUrlPolicy.check("https://example.com"))
        assertEquals(ApiUrlPolicy.Check.Https, ApiUrlPolicy.check("  https://example.com/api  "))
    }

    @Test
    fun `public http warns`() {
        assertEquals(ApiUrlPolicy.Check.PlainHttpPublic, ApiUrlPolicy.check("http://example.com"))
        assertEquals(ApiUrlPolicy.Check.PlainHttpPublic, ApiUrlPolicy.check("http://example.com:8080/api"))
        assertEquals(ApiUrlPolicy.Check.PlainHttpPublic, ApiUrlPolicy.check("HTTP://EXAMPLE.COM"))
        assertEquals(ApiUrlPolicy.Check.PlainHttpPublic, ApiUrlPolicy.check("http://172.32.0.1"))
        assertEquals(ApiUrlPolicy.Check.PlainHttpPublic, ApiUrlPolicy.check("http://8.8.8.8"))
    }

    @Test
    fun `lan and loopback http are exempt`() {
        assertEquals(ApiUrlPolicy.Check.PlainHttpLocal, ApiUrlPolicy.check("http://192.168.1.10:8080"))
        assertEquals(ApiUrlPolicy.Check.PlainHttpLocal, ApiUrlPolicy.check("http://10.0.0.5"))
        assertEquals(ApiUrlPolicy.Check.PlainHttpLocal, ApiUrlPolicy.check("http://172.16.0.1"))
        assertEquals(ApiUrlPolicy.Check.PlainHttpLocal, ApiUrlPolicy.check("http://172.31.255.255"))
        assertEquals(ApiUrlPolicy.Check.PlainHttpLocal, ApiUrlPolicy.check("http://127.0.0.1:8080"))
        assertEquals(ApiUrlPolicy.Check.PlainHttpLocal, ApiUrlPolicy.check("http://localhost:8080"))
        assertEquals(ApiUrlPolicy.Check.PlainHttpLocal, ApiUrlPolicy.check("http://nas.local"))
        assertEquals(ApiUrlPolicy.Check.PlainHttpLocal, ApiUrlPolicy.check("http://moon-tv"))
    }

    @Test
    fun `empty or schemeless is invalid`() {
        assertEquals(ApiUrlPolicy.Check.Invalid, ApiUrlPolicy.check(""))
        assertEquals(ApiUrlPolicy.Check.Invalid, ApiUrlPolicy.check("   "))
        assertEquals(ApiUrlPolicy.Check.Invalid, ApiUrlPolicy.check("example.com"))
        assertEquals(ApiUrlPolicy.Check.Invalid, ApiUrlPolicy.check("http://"))
    }

    @Test
    fun `https without host is invalid`() {
        // B14-P2-5：https 分支旧实现直接放行，`https://` 空地址可保存。
        assertEquals(ApiUrlPolicy.Check.Invalid, ApiUrlPolicy.check("https://"))
        assertEquals(ApiUrlPolicy.Check.Invalid, ApiUrlPolicy.check("https://:8080"))
        assertEquals(ApiUrlPolicy.Check.Invalid, ApiUrlPolicy.check("https://exa mple.com"))
        assertEquals(ApiUrlPolicy.Check.Invalid, ApiUrlPolicy.check("https://[::1"))
        // 合法 https 仍通过（含 IPv6 字面地址）。
        assertEquals(ApiUrlPolicy.Check.Https, ApiUrlPolicy.check("https://example.com"))
        assertEquals(ApiUrlPolicy.Check.Https, ApiUrlPolicy.check("https://[2001:db8::1]"))
        assertEquals(ApiUrlPolicy.Check.Https, ApiUrlPolicy.check("https://[::1]:8080/api"))
    }

    @Test
    fun `ipv6 literal host is judged whole`() {
        // B14-P2-5：IPv6 字面地址按 [...] 取完整 host 再判本地——旧实现按 :
        // 截断后无点、一律当成本地，公网 IPv6 被当成局域网、不提示明文风险。
        assertEquals(ApiUrlPolicy.Check.PlainHttpPublic, ApiUrlPolicy.check("http://[2001:db8::1]"))
        assertEquals(ApiUrlPolicy.Check.PlainHttpPublic, ApiUrlPolicy.check("http://[2001:db8::1]:8080/api"))
        assertEquals(ApiUrlPolicy.Check.PlainHttpLocal, ApiUrlPolicy.check("http://[::1]:8080"))
        assertEquals(ApiUrlPolicy.Check.PlainHttpLocal, ApiUrlPolicy.check("http://[fe80::1]"))
        assertEquals(ApiUrlPolicy.Check.PlainHttpLocal, ApiUrlPolicy.check("http://[fc00::1]"))
        assertEquals(ApiUrlPolicy.Check.PlainHttpLocal, ApiUrlPolicy.check("http://[fd12::1]"))
        assertEquals(ApiUrlPolicy.Check.Invalid, ApiUrlPolicy.check("http://[2001:db8::1"))
    }

    @Test
    fun `userinfo does not spoof local host`() {
        // 第 107 轮：旧实现不剥 userinfo，@ 前的 127.0.0.1 被当 host
        // 判局域网，真 host 是 @ 后的公网域名却不提示明文风险。
        assertEquals(ApiUrlPolicy.Check.PlainHttpPublic, ApiUrlPolicy.check("http://127.0.0.1@example.com"))
        assertEquals(ApiUrlPolicy.Check.PlainHttpPublic, ApiUrlPolicy.check("http://192.168.1.10@example.com:8080/api"))
        assertEquals(ApiUrlPolicy.Check.PlainHttpPublic, ApiUrlPolicy.check("http://localhost@[2001:db8::1]"))
        // 带账号的真局域网地址仍免提示（含 IPv6 回环）。
        assertEquals(ApiUrlPolicy.Check.PlainHttpLocal, ApiUrlPolicy.check("http://user:pass@192.168.1.10:8080"))
        assertEquals(ApiUrlPolicy.Check.PlainHttpLocal, ApiUrlPolicy.check("http://user@[::1]:8080"))
        // @ 后无 host 即非法。
        assertEquals(ApiUrlPolicy.Check.Invalid, ApiUrlPolicy.check("http://example.com@"))
    }

    @Test
    fun `fragment trailing dot and link local`() {
        // 第 107 轮：#片段、FQDN 尾点旧实现误判公网；169.254/16 链路
        // 本地旧实现未认；IP 段越界（10.999.1.1）旧实现误判局域网。
        assertEquals(ApiUrlPolicy.Check.PlainHttpLocal, ApiUrlPolicy.check("http://192.168.1.10#section"))
        assertEquals(ApiUrlPolicy.Check.PlainHttpLocal, ApiUrlPolicy.check("http://localhost.:8080"))
        assertEquals(ApiUrlPolicy.Check.PlainHttpLocal, ApiUrlPolicy.check("http://nas.local."))
        assertEquals(ApiUrlPolicy.Check.PlainHttpLocal, ApiUrlPolicy.check("http://192.168.1.10."))
        assertEquals(ApiUrlPolicy.Check.PlainHttpLocal, ApiUrlPolicy.check("http://169.254.1.5:8080"))
        assertEquals(ApiUrlPolicy.Check.PlainHttpPublic, ApiUrlPolicy.check("http://10.999.1.1"))
        assertEquals(ApiUrlPolicy.Check.PlainHttpPublic, ApiUrlPolicy.check("http://169.253.1.5"))
    }
}
