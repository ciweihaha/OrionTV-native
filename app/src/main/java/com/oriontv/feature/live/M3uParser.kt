package com.oriontv.feature.live

import com.oriontv.core.util.AppLog
import kotlinx.serialization.Serializable

/**
 * M3U 解析（plan §5.3）：
 * - 逐行解析 `#EXTINF:`，取第一个不在双引号内的逗号之后为台名；
 * - 属性取 `tvg-logo`、`group-title`、`tvg-id`（属性名大小写不敏感）；
 * - 下一行非 `#` 开头且含 `://` 的为流地址；`#EXTINF` 与地址之间的
 *   `#` 行（`#EXTVLCOPT`、`#EXTGRP` 等）跳过继续找地址，遇下一个
 *   `#EXTINF` 才停；
 * - 同一 URL 只留第一次出现；`id` 即 URL 本身；
 * - 同名频道合并多线路（`urls[]`，`url` 恒等于 `urls[0]`，台名为 `Unknown` 的不参与合并），
 *   合并时同步更新 byName（否则第 3 条同名线路 `indexOf` 返回 -1 崩溃），
 *   首条 tvgId/logo/group 为空时用后条补齐；
 * - 第 92 轮：每条线路的请求头（`urlHeaders`，与 `urls` 平行）——认两种写法：
 *   `#EXTVLCOPT:http-user-agent=…` / `http-referrer=…` 行（在 EXTINF 与地址之间），
 *   与地址管道后缀 `url|User-Agent=…&Referer=…`（TVBox 系源常用）。旧实现两种
 *   都不认：EXTVLCOPT 被当普通 `#` 行跳过、管道后缀原样喂给播放器当 URL，
 *   这类台必播不出（CDN 按 UA/Referer 拦截或地址本身非法）。
 * `getPlayableUrl` 是恒等函数，流地址直接播放；没有任何 302 特殊处理。
 */
object M3uParser {

    /**
     * 第 7 轮 D7-P2-8：解析出的频道数上限——之前只有 5MB 体上限兜底，极端源
     * （5MB 全是短行频道）可产出数万条 Channel，进内存列表、缓存编解码与
     * UI；与体上限双保险。5MB 体约数千台已是极端，20000 条只拦异常源，
     * 真实源远达不到；超限截断并记日志，不静默丢数据。
     */
    const val MAX_CHANNELS = 20_000

    /**
     * 第 8 轮 D8-P2-4：`#EXTINF:` 行头大小写不敏感——源文件用小写 `#extinf:`
     * 时旧实现整份解析出 0 台、直播空态；行内属性名同样不区分大小写
     * （extractAttrs 把 key 归一化成小写，`TVG-LOGO`/`TVG-ID` 不再丢失）。
     * 内外两处循环都要走这里：内层不认小写时，无地址的频道会把
     * 下一个小写 `#extinf:` 行当 `#` 行跳过、误吞下一台的地址。
     */
    internal fun isExtinfLine(line: String): Boolean =
        line.startsWith("#EXTINF:", ignoreCase = true)

    @Serializable
    data class Channel(
        val id: String,
        val name: String,
        val logo: String? = null,
        val group: String? = null,
        val tvgId: String? = null,
        /** 多线路；url 恒等于 urls[0]（urls 为空时为空串，不崩溃）。 */
        val urls: List<String>,
        /**
         * 与 [urls] 平行的每条线路请求头（第 92 轮）：下标对齐，无头的线路是
         * 空 map；旧缓存 JSON 没有这个字段时解码取默认空列表（兼容）。
         */
        val urlHeaders: List<Map<String, String>> = emptyList(),
    ) {
        val url: String get() = urls.firstOrNull().orEmpty()

        /** 第 [index] 条线路的请求头（越界/旧缓存无此字段时为空 map）。 */
        fun headersAt(index: Int): Map<String, String> =
            urlHeaders.getOrNull(index).orEmpty()

        /** 指定线路 URL 的请求头（预加载下一台时按 URL 查；查不到为空 map）。 */
        fun headersFor(url: String): Map<String, String> {
            val index = urls.indexOf(url)
            return if (index >= 0) headersAt(index) else emptyMap()
        }
    }

    fun parse(content: String): List<Channel> {
        val lines = content.lines()
        val parsed = mutableListOf<Channel>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (isExtinfLine(line)) {
                val name = extractName(line)
                val attrs = extractAttrs(line)
                // 下一行非 # 开头且含 :// 的为流地址；#EXTINF 与地址之间的
                // # 行（#EXTVLCOPT、#EXTGRP 等）跳过继续找，遇下一个 #EXTINF 才停。
                var j = i + 1
                var url: String? = null
                // 第 92 轮：EXTINF 与地址之间的 #EXTVLCOPT 请求头行先收下，
                // 不再当普通 # 行丢掉。
                val vlcOptHeaders = mutableMapOf<String, String>()
                while (j < lines.size) {
                    val next = lines[j].trim()
                    if (next.isEmpty()) {
                        j++
                        continue
                    }
                    if (isExtinfLine(next)) break
                    if (next.startsWith("#")) {
                        parseVlcOptHeader(next)?.let { (k, v) -> vlcOptHeaders[k] = v }
                        j++
                        continue
                    }
                    if (next.contains("://")) {
                        url = next
                        break
                    }
                    // A6-P2-6：非 #、非 URL 行（相对路径/脏行）跳过继续找，不丢
                    // 整条频道——旧实现遇这种行直接 break，url 保持 null，
                    // 该台被吞掉（下一行若是真地址也被错过）。
                    j++
                }
                if (url != null) {
                    // 第 92 轮：管道后缀拆头（管道头优先于 EXTVLCOPT 同名头，
                    // 它是写在地址上的、更贴近这条线路本身）。
                    val (cleanUrl, pipeHeaders) = splitPipeHeaders(url)
                    parsed.add(
                        Channel(
                            id = cleanUrl,
                            name = name,
                            logo = attrs["tvg-logo"],
                            group = attrs["group-title"],
                            tvgId = attrs["tvg-id"],
                            urls = listOf(cleanUrl),
                            urlHeaders = listOf(vlcOptHeaders + pipeHeaders),
                        ),
                    )
                    // 只有找到流地址才跳过 URL 行；没找到时下一行可能是
                    // 紧跟的 #EXTINF（上一个台缺地址），必须留给下轮处理，
                    // 否则会把下一个频道整个吞掉。
                    i = j
                }
            }
            i++
        }
        // 同一 URL 只留第一次出现
        val deduped = parsed.distinctBy { it.url }
        // 同名频道合并多线路（台名 Unknown 的不参与合并；D-P2-5：合并按名字
        // 大小写不敏感，与 EPG 的大小写不敏感匹配一致——CCTV1 与 cctv1 是同一台）。
        val merged = mutableListOf<Channel>()
        val byName = LinkedHashMap<String, Channel>()
        // 第 70 轮：同名合并的下标索引——原来每次合并都 merged.indexOf(existing)
        // 线性扫全表；同名线路多的源（上万台里几千条同名）即 O(n²)。下标随合并
        // 就地更新，不随 copy 替换失效（旧 indexOf 在对象被 copy 替换后曾因
        // 找不到旧对象返回 -1 越界崩溃，见下行旧注释）。
        val indexByName = HashMap<String, Int>()
        for (channel in deduped) {
            if (channel.name == "Unknown") {
                merged.add(channel)
                continue
            }
            val mergeKey = channel.name.lowercase()
            val existing = byName[mergeKey]
            if (existing == null) {
                byName[mergeKey] = channel
                indexByName[mergeKey] = merged.size
                merged.add(channel)
            } else {
                // 首条 tvgId/logo/group 为空时用后条补齐（只补空项，不覆盖首条）。
                val mergedChannel = existing.copy(
                    urls = existing.urls + channel.url,
                    // 第 92 轮：请求头与 urls 平行追加；旧缓存解出的频道
                    // urlHeaders 可能比 urls 短，先补齐空 map 再追加保对齐。
                    urlHeaders = existing.urlHeaders.padTo(existing.urls.size) +
                        channel.headersAt(0),
                    logo = existing.logo?.takeIf { it.isNotBlank() } ?: channel.logo,
                    group = existing.group?.takeIf { it.isNotBlank() } ?: channel.group,
                    tvgId = existing.tvgId?.takeIf { it.isNotBlank() } ?: channel.tvgId,
                )
                merged[indexByName.getValue(mergeKey)] = mergedChannel
                byName[mergeKey] = mergedChannel
            }
        }
        // D7-P2-8：频道数上限——超限截断并记日志（与 5MB 体上限双保险）。
        if (merged.size > MAX_CHANNELS) {
            AppLog.w(
                "M3uParser",
                "M3U 频道数 ${merged.size} 超上限 $MAX_CHANNELS，只保留前 $MAX_CHANNELS 条",
            )
            return merged.take(MAX_CHANNELS)
        }
        return merged
    }

    /** 取第一个不在双引号内的逗号之后为台名。 */
    internal fun extractName(extinf: String): String {
        var inQuotes = false
        for (idx in extinf.indices) {
            when (extinf[idx]) {
                '"' -> inQuotes = !inQuotes
                ',' -> if (!inQuotes) {
                    return extinf.substring(idx + 1).trim().ifEmpty { "Unknown" }
                }
            }
        }
        return "Unknown"
    }

    /**
     * 第 70 轮：属性 Regex 只编一次——原来 extractAttrs 每调一次（每条 #EXTINF，
     * 上万台即上万次）都现编。
     */
    private val ATTR_REGEX = Regex("""([\w-]+)="([^"]*)"""")

    /**
     * 取 key="value" 形式的属性；属性名不区分大小写（key 归一化成小写）。
     * 第 105 轮：只扫台名逗号之前的部分——原来整行扫描，台名里写
     * tvg-logo="..." 会覆盖真台标/分组，脏源可借台名串改频道元数据。
     */
    internal fun extractAttrs(extinf: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        var inQuotes = false
        var attrEnd = extinf.length
        for (idx in extinf.indices) {
            when (extinf[idx]) {
                '"' -> inQuotes = !inQuotes
                ',' -> if (!inQuotes) {
                    attrEnd = idx
                    break
                }
            }
        }
        for (match in ATTR_REGEX.findAll(extinf.substring(0, attrEnd))) {
            result[match.groupValues[1].lowercase()] = match.groupValues[2]
        }
        return result
    }

    /** 每条线路最多收的请求头个数（脏源防爆；真实源 1–3 个）。 */
    internal const val MAX_HEADERS_PER_URL = 8

    /** 单个请求头值的长度上限（UA 再长也远不到 1KB）。 */
    internal const val MAX_HEADER_VALUE_LENGTH = 1024

    /**
     * 第 92 轮：解析 `#EXTVLCOPT:` 行里的请求头，只认
     * `http-user-agent=` / `http-referrer=` / `http-referer=` 三种键
     * （大小写不敏感），归一成 `User-Agent` / `Referer`；其他 EXTVLCOPT
     * 选项（缓存、字幕等）返回 null 照旧跳过。值为空也返回 null。
     */
    internal fun parseVlcOptHeader(line: String): Pair<String, String>? {
        val prefix = "#EXTVLCOPT:"
        if (!line.startsWith(prefix, ignoreCase = true)) return null
        val body = line.substring(prefix.length).trim()
        val eq = body.indexOf('=')
        if (eq <= 0) return null
        val key = body.substring(0, eq).trim().lowercase()
        val value = body.substring(eq + 1).trim()
        if (value.isEmpty() || value.length > MAX_HEADER_VALUE_LENGTH) return null
        val headerName = when (key) {
            "http-user-agent" -> "User-Agent"
            "http-referrer", "http-referer" -> "Referer"
            else -> return null
        }
        return headerName to value
    }

    /**
     * 第 92 轮：拆地址管道后缀 `url|User-Agent=…&Referer=…`（TVBox 系源
     * 常用写法，值常 URL 编码）。只认 User-Agent / Referer / Referrer 三个
     * 头名（大小写不敏感）；管道后解析不出任何认得的头时原样返回整串
     * （不误伤地址里合法的 `|`）。认得时返回干净地址 + 头 map。
     */
    internal fun splitPipeHeaders(rawUrl: String): Pair<String, Map<String, String>> {
        val pipe = rawUrl.indexOf('|')
        if (pipe <= 0) return rawUrl to emptyMap()
        val headers = mutableMapOf<String, String>()
        for (part in rawUrl.substring(pipe + 1).split('&')) {
            if (headers.size >= MAX_HEADERS_PER_URL) break
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val headerName = when (part.substring(0, eq).trim().lowercase()) {
                "user-agent" -> "User-Agent"
                "referer", "referrer" -> "Referer"
                else -> continue
            }
            val value = decodeHeaderValue(part.substring(eq + 1).trim())
            if (value.isEmpty() || value.length > MAX_HEADER_VALUE_LENGTH) continue
            headers[headerName] = value
        }
        if (headers.isEmpty()) return rawUrl to emptyMap()
        return rawUrl.substring(0, pipe) to headers
    }

    /**
     * 管道头值常百分号编码（`%20` 等）；只解 %XX、不动 `+`——第 105 轮：
     * 原来用 URLDecoder（表单编码），UA/Referer 里的 + 被误解成空格，
     * CDN 按头校验时对不上。非法 % 序列原样保留，不丢头。
     */
    private fun decodeHeaderValue(value: String): String {
        if (!value.contains('%')) return value
        val bytes = java.io.ByteArrayOutputStream(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '%' && i + 2 < value.length) {
                val hex = value.substring(i + 1, i + 3).toIntOrNull(16)
                if (hex != null) {
                    bytes.write(hex)
                    i += 3
                    continue
                }
            }
            bytes.write(c.toString().toByteArray(Charsets.UTF_8))
            i++
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    /** 把平行头列表补齐到 [size] 长（缺位补空 map），保与 urls 下标对齐。 */
    private fun List<Map<String, String>>.padTo(size: Int): List<Map<String, String>> =
        if (this.size >= size) this else this + List(size - this.size) { emptyMap() }
}
