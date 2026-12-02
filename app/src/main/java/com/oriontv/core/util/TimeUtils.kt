package com.oriontv.core.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/** 时间工具。 */
object TimeUtils {
    /**
     * 第 70 轮：parseXmltvTime 的两个 Regex 只编一次——原来每调一次
     *（每条 EPG 节目两条时间，整份 EPG 即数万次调用）都现编两个 Regex。
     * 第 89 轮：带时区的主格式走手写快速解析（见 parseXmltvTimeFast），
     * 这两个 Regex 只剩兜底路径在用。
     */
    private val COLON_TZ_REGEX = Regex("([+-]\\d{2}):(\\d{2})$")
    private val ATTACHED_TZ_REGEX = Regex("^(\\d{14})([+-]\\d{4})$")

    /** 第 89 轮：formatClock 的格式器按线程复用（SimpleDateFormat 非线程安全，不能全局共享）。 */
    private class ClockFormat(var locale: Locale, val format: SimpleDateFormat)

    private val clockFormats = ThreadLocal<ClockFormat>()

    /** 秒 → "mm:ss" / "hh:mm:ss"。 */
    fun formatDuration(seconds: Long): String {
        val s = seconds.coerceAtLeast(0)
        val hours = TimeUnit.SECONDS.toHours(s)
        val minutes = TimeUnit.SECONDS.toMinutes(s) % 60
        val secs = s % 60
        return if (hours > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, secs)
        }
    }

    /** 毫秒时间戳 → "HH:mm"。 */
    fun formatClock(millis: Long): String {
        // 第 89 轮：原来每次调用都新建 SimpleDateFormat（直播面板/信息条
        // 每次重组都要格式化多条节目时间）；改按线程复用，locale 变化时重建，
        // 时区仍每次按当前默认时区设置，行为与新建一致。
        val locale = Locale.getDefault()
        var holder = clockFormats.get()
        if (holder == null || holder.locale != locale) {
            holder = ClockFormat(locale, SimpleDateFormat("HH:mm", locale))
            clockFormats.set(holder)
        }
        holder.format.timeZone = TimeZone.getDefault()
        return holder.format.format(Date(millis))
    }

    /** XMLTV 时间主格式 yyyyMMddHHmmss +0800，带兜底（无时区/冒号时区/无空格贴时区）。 */
    fun parseXmltvTime(raw: String): Long? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        // 第 89 轮：带时区的主格式先走快速解析——原来每条时间都要新建
        // SimpleDateFormat（构造要解析 pattern、分配日历），整份 EPG
        // 上万条节目就是数万次构造。快速路径只认确切形状（14 位数字 +
        // 可选空格 + ±HHMM / ±HH:MM），形状不符或数值非法时返回 null
        // 落到下面的兜底，兜底行为与之前完全一致。
        parseXmltvTimeFast(trimmed)?.let { return it }
        // 冒号时区 "+08:00" → "+0800"；无空格贴时区 "…120000+0800" → 补空格。
        val normalized = trimmed
            .replace(COLON_TZ_REGEX, "$1$2")
            .replace(ATTACHED_TZ_REGEX, "$1 $2")
        // 带时区分支：以字符串里的时区为准；无时区分支：按本地时间解析
        //（RN 同款；之前统一按 UTC，CST 下会偏 8 小时，P1-4）。
        for (pattern in listOf("yyyyMMddHHmmss Z", "yyyyMMddHHmmss ZZZ")) {
            try {
                val sdf = SimpleDateFormat(pattern, Locale.US)
                sdf.isLenient = false
                sdf.timeZone = TimeZone.getTimeZone("UTC")
                return sdf.parse(normalized)?.time
            } catch (_: Exception) {
                // 换下一个格式重试
            }
        }
        return try {
            val sdf = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
            sdf.isLenient = false
            sdf.timeZone = TimeZone.getDefault()
            sdf.parse(normalized)?.time
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 带时区 XMLTV 时间的快速解析（第 89 轮）：只认
     * `yyyyMMddHHmmss` + 可选空格 + `±HHMM`/`±HH:MM` 的确切形状，
     * 数值按严格日历校验（月/日/时/分/秒越界即返回 null 交兜底）。
     * 无时区输入返回 null（本地时区含夏令时，继续走兜底）。
     */
    private fun parseXmltvTimeFast(s: String): Long? {
        if (s.length < 19) return null // 14 位时间 + 符号 + 4 位时区
        val year = fixedInt(s, 0, 4) ?: return null
        val month = fixedInt(s, 4, 2) ?: return null
        val day = fixedInt(s, 6, 2) ?: return null
        val hour = fixedInt(s, 8, 2) ?: return null
        val minute = fixedInt(s, 10, 2) ?: return null
        val second = fixedInt(s, 12, 2) ?: return null
        var i = 14
        while (i < s.length && s[i] == ' ') i++
        if (i >= s.length) return null
        val sign = when (s[i]) {
            '+' -> 1
            '-' -> -1
            else -> return null
        }
        i++
        val offsetHour = fixedInt(s, i, 2) ?: return null
        i += 2
        if (i < s.length && s[i] == ':') i++
        val offsetMinute = fixedInt(s, i, 2) ?: return null
        i += 2
        if (i != s.length) return null
        if (year !in 1..9999 || month !in 1..12 || hour !in 0..23 ||
            minute !in 0..59 || second !in 0..59 ||
            offsetHour !in 0..23 || offsetMinute !in 0..59 ||
            day !in 1..daysInMonth(year, month)
        ) {
            return null
        }
        val epochSeconds = daysFromCivil(year, month, day) * 86_400L +
            hour * 3_600L + minute * 60L + second -
            sign * (offsetHour * 3_600L + offsetMinute * 60L)
        return epochSeconds * 1_000L
    }

    /** 定长十进制整数；任一位非数字返回 null。 */
    private fun fixedInt(s: String, start: Int, length: Int): Int? {
        if (start < 0 || start + length > s.length) return null
        var value = 0
        for (i in start until start + length) {
            val digit = s[i] - '0'
            if (digit !in 0..9) return null
            value = value * 10 + digit
        }
        return value
    }

    private fun daysInMonth(year: Int, month: Int): Int = when (month) {
        1, 3, 5, 7, 8, 10, 12 -> 31
        4, 6, 9, 11 -> 30
        else -> if (isLeapYear(year)) 29 else 28
    }

    private fun isLeapYear(year: Int): Boolean =
        year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)

    /** 公历日期 → 1970-01-01 起的天数（Howard Hinnant 的 days_from_civil）。 */
    private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
        val y = if (month <= 2) year - 1 else year
        val era = Math.floorDiv(y, 400)
        val yoe = y - era * 400 // [0, 399]
        val mp = (month + 9) % 12 // 3 月=0 … 2 月=11
        val doy = (153 * mp + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097L + doe - 719_468L
    }
}
