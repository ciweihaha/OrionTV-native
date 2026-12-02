package com.oriontv.core.util

import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** XMLTV 时间解析测试（第 4 轮 P1-4）。锚点：2026-11-14 12:00 +0800 = 1794628800000。 */
class TimeUtilsTest {

    @Test
    fun `parses spaced timezone`() {
        assertEquals(1794628800000L, TimeUtils.parseXmltvTime("20261114120000 +0800"))
    }

    @Test
    fun `parses glued timezone without space`() {
        assertEquals(1794628800000L, TimeUtils.parseXmltvTime("20261114120000+0800"))
    }

    @Test
    fun `parses colon timezone`() {
        assertEquals(1794628800000L, TimeUtils.parseXmltvTime("20261114120000 +08:00"))
    }

    @Test
    fun `parses timezone-less time as local time`() {
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            // 12:00 本地（+08:00）= 04:00 UTC
            assertEquals(1794628800000L, TimeUtils.parseXmltvTime("20261114120000"))
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            // 12:00 本地（UTC）= 12:00 UTC，比 +08:00 的同一写法晚 8 小时
            assertEquals(1794657600000L, TimeUtils.parseXmltvTime("20261114120000"))
        } finally {
            TimeZone.setDefault(original)
        }
    }

    @Test
    fun `parses glued colon timezone`() {
        // 第 89 轮快速路径：无空格 + 冒号时区与主格式等价。
        assertEquals(1794628800000L, TimeUtils.parseXmltvTime("20261114120000+08:00"))
    }

    @Test
    fun `parses negative timezone offset`() {
        // 12:00 -0500 = 17:00 UTC，比 +0800 的同一写法晚 13 小时。
        assertEquals(1794675600000L, TimeUtils.parseXmltvTime("20261114120000 -0500"))
    }

    @Test
    fun `parses leap day and year boundary`() {
        // 2024 是闰年，2 月 29 日合法；2026-12-31 23:59:59 与次日零点差 1 秒。
        assertEquals(1709179200000L, TimeUtils.parseXmltvTime("20240229120000 +0800"))
        assertEquals(1798732799000L, TimeUtils.parseXmltvTime("20261231235959 +0800"))
        assertEquals(1798732800000L, TimeUtils.parseXmltvTime("20270101000000 +0800"))
    }

    @Test
    fun `returns null for invalid input`() {
        assertNull(TimeUtils.parseXmltvTime("not-a-time"))
        assertNull(TimeUtils.parseXmltvTime(""))
        assertNull(TimeUtils.parseXmltvTime("20261301120000 +0800"))
        // 第 89 轮：快速路径的严格日历校验——2 月 30 日、非闰年 2 月 29 日、
        // 24 点、60 分、60 秒都非法（兜底的严格解析同样拒绝）。
        assertNull(TimeUtils.parseXmltvTime("20260230120000 +0800"))
        assertNull(TimeUtils.parseXmltvTime("20250229120000 +0800"))
        assertNull(TimeUtils.parseXmltvTime("20261114240000 +0800"))
        assertNull(TimeUtils.parseXmltvTime("20261114126000 +0800"))
        assertNull(TimeUtils.parseXmltvTime("20261114120060 +0800"))
    }
}
