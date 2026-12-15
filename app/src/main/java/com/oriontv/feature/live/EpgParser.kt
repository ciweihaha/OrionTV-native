package com.oriontv.feature.live

import com.oriontv.core.util.TimeUtils
import kotlinx.serialization.Serializable
import java.io.StringReader
import com.oriontv.core.util.AppLog
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.xml.sax.InputSource

/**
 * EPG 解析（plan §5.3）：XMLTV，地址硬编码 https://ysp.ciweihaha.dpdns.org/epg.xml，
 * 与 live.m3u 的 tvg-id 是同一套 id。
 * - `<channel id>` + `display-name`、`<programme channel start stop>` + `<title>`，
 *   支持 CDATA 与 XML 实体；
 * - 时间主格式 `yyyyMMddHHmmss +0800`，有无时区/冒号时区兜底，非法值拦下，
 *   `endAt <= startAt` 的节目丢弃；
 * - 匹配先按 `tvg-id` 精确，对不上按归一化名字（去空白/连字符/下划线 + 小写）匹配。
 *
 * 用 javax.xml 解析（纯 JVM），便于本地单测；不要用 android.util.Xml。
 */
object EpgParser {

    /**
     * 内部实体声明上限（D-P1-3）：真实 EPG 的 DOCTYPE 是外部
     * `<!DOCTYPE tv SYSTEM "xmltv.dtd">`，不含内部 `<!ENTITY`；
     * 超过上限即按投毒处理、拒绝解析（billion laughs 式膨胀的第一道关）。
     * 第二道是 FEATURE_SECURE_PROCESSING（JVM 解析器自带膨胀上限兜底；
     * Android 不支持该特性时只记 warning，见 trySetSecureProcessing）。
     */
    internal const val MAX_ENTITY_DECLARATIONS = 5

    /**
     * 第 9 轮 D9-P2-4：解析出的节目数上限——与 M3uParser.MAX_CHANNELS=20_000
     * 对称（M3U 第 7 轮已堵同款口，EPG 漏了）。只有 3MB 体上限时，按当前
     * 密度（413KB ≈ 2,569 条）3MB 约 1.8 万条，未超 2 万；但标题短、台多
     * 的源可塞数万条 programme，全进内存与缓存编解码；超限截断并记日志，
     * 不静默丢数据。
     */
    const val MAX_PROGRAMMES = 20_000

    /** EPG 安全拒绝：防护不可用或疑似实体膨胀攻击时抛，调用方按“拉取失败”回落旧缓存。 */
    class EpgSecurityException(message: String) : Exception(message)

    /** 预扫描：内部 `<!ENTITY` 声明超过上限直接拒绝，不进解析器。 */
    internal fun checkEntityDeclarations(xml: String) {
        var count = 0
        var idx = xml.indexOf("<!ENTITY")
        while (idx >= 0) {
            count++
            if (count > MAX_ENTITY_DECLARATIONS) {
                throw EpgSecurityException(
                    "EPG 含 $count 条内部实体声明（上限 $MAX_ENTITY_DECLARATIONS），" +
                        "疑似实体膨胀攻击，拒绝解析",
                )
            }
            idx = xml.indexOf("<!ENTITY", idx + 1)
        }
    }

    /**
     * 第 74 轮：FEATURE_SECURE_PROCESSING 设不上不再抛错——它是 JAXP
     * 标准特性，但 Android 全版本都不支持（AOSP DocumentBuilderFactory
     * 注明不支持，Android 官方文档亦然），setFeature 直接抛
     * ParserConfigurationException。旧实现把它当必选项、设不上就抛
     * EpgSecurityException 拒绝解析：JVM 单测用的 JDK 解析器支持 FSP，
     * 全部通过；真机（Android 7.0）上每次解析都在这里抛错，节目单永远
     * 拉不到——且抛错点在 AppLog.i 之前，logcat 里零行 EPG 解析日志，
     * 线上完全无法定位。改成与其他五项安全特性同款：返回是否成功设上，
     * 失败只记 warning、继续解析。剩余防护仍在：内部实体声明预扫描
     * （checkEntityDeclarations，上限 5 条）是防 billion laughs 的主
     * 防线，外部 DTD/Schema 与外部实体加载也都尽量关闭；EPG 源是固定
     * 的同源地址（ysp.ciweihaha.dpdns.org），不是用户输入的 XML。
     */
    internal fun trySetSecureProcessing(factory: DocumentBuilderFactory): Boolean =
        runCatching {
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            true
        }.getOrDefault(false)

    @Serializable
    data class Programme(
        val channelId: String,
        val title: String,
        val startAt: Long,
        val endAt: Long,
    )

    @Serializable
    data class EpgData(
        /** channel id → 节目列表（按开始时间排序）。 */
        val programmesByChannel: Map<String, List<Programme>>,
        /** channel id → 台名。 */
        val channelNames: Map<String, String>,
    ) {
        /**
         * 第 89 轮：小写 id → 节目列表索引（首次出现优先，与旧线性扫描
         * firstOrNull 的大小写不敏感匹配同序）。委托属性不进缓存 JSON，
         * 缓存格式不变；反序列化后首次查找时懒建。
         */
        internal val programmesByLowerId: Map<String, List<Programme>> by lazy(
            LazyThreadSafetyMode.PUBLICATION,
        ) {
            val index = LinkedHashMap<String, List<Programme>>()
            for ((id, programmes) in programmesByChannel) {
                index.putIfAbsent(id.lowercase(), programmes)
            }
            index
        }

        /**
         * 第 89 轮：归一化台名 → 节目列表索引（首次出现优先；无台名的
         * channel 不进索引，与旧线性扫描跳过 name==null 的条目一致）。
         */
        internal val programmesByNormalizedName: Map<String, List<Programme>> by lazy(
            LazyThreadSafetyMode.PUBLICATION,
        ) {
            val index = LinkedHashMap<String, List<Programme>>()
            for ((id, programmes) in programmesByChannel) {
                val name = channelNames[id] ?: continue
                index.putIfAbsent(EpgParser.normalizeName(name), programmes)
            }
            index
        }

        /**
         * 第 90 轮：全表最大 endAt（懒算一次）。hasFutureProgramme 原来
         * 每次都 any{} 扫全表——有未播完节目时短路快，但全表过期（正是
         * 缓存新鲜判据要拦的场景）时要把上万条节目全扫完；改查这个
         * 最大值后判据恒为 O(1)，结果与全表扫描完全一致。委托属性
         * 不进缓存 JSON，缓存格式不变。
         */
        internal val maxEndAt: Long by lazy(LazyThreadSafetyMode.PUBLICATION) {
            var max = Long.MIN_VALUE
            for (programmes in programmesByChannel.values) {
                for (programme in programmes) {
                    if (programme.endAt > max) max = programme.endAt
                }
            }
            max
        }
    }

    /**
     * 解析 EPG XML。factory 参数仅供单测注入（模拟 Android 解析器行为）；
     * 生产调用用默认的 DocumentBuilderFactory.newInstance()。
     * 第 94 轮：[pruneEndedBeforeMs] 剪枝——备用节目单（fanmingming e.xml）
     * 是多日合集（实测 2026-12-15：6.1MB、34,445 条、覆盖 8 天），不剪枝
     * 时前几天的过期节目先把 MAX_PROGRAMMES 上限占满，后面的台整台被截断；
     * 剪掉 endAt <= 该时刻的节目且不计入上限，留下的才是今天起的节目。
     * 默认不剪（主源是单日文件，且过期检测靠“非空但全过期”判失败信号，
     * 剪了会把过期文件伪装成合法空源）。
     */
    fun parse(
        xml: String,
        factory: DocumentBuilderFactory = DocumentBuilderFactory.newInstance(),
        pruneEndedBeforeMs: Long = Long.MIN_VALUE,
    ): EpgData {
        checkEntityDeclarations(xml)
        factory.isNamespaceAware = false
        // 第 74 轮（v2.0.12）：不要调 factory.isXIncludeAware = false——
        // XInclude 默认就是关的，EPG（XMLTV）从不用 xi:include；而 Android
        // 的 DocumentBuilderFactoryImpl 没有覆写 setXIncludeAware，继承的
        // 基类实现直接抛 UnsupportedOperationException（"This parser does
        // not support specification \"Unknown\" version \"0.0\""），parse
        // 在打第一行日志前就抛错，fetchEpg 吞掉后只剩 toast，logcat 里零行
        // EPG 日志（v2.0.11 平板复测 2026-11-19 02:36 的唯一一行 EPG 日志
        // 就是这个异常）。删掉这行即可，防护不受影响。
        // 防 XXE：真实节目单以 `<!DOCTYPE tv SYSTEM "xmltv.dtd">` 开头，
        // disallow-doctype-decl 会直接拒掉整份 EPG（P0-1），故不禁用 DOCTYPE；
        // 改为禁止拉取外部 DTD/Schema（JAXP 属性名用字符串常量——Android 的
        // javax.xml.XMLConstants 没有 ACCESS_EXTERNAL_DTD/SCHEMA 这两个字段），
        // 再关外部实体与外部 DTD 加载。
        //
        // 第 74 轮：FEATURE_SECURE_PROCESSING 是可选项（见 trySetSecureProcessing），
        // 不再硬要求——Android 全版本都不支持，硬要求等于真机永远拒绝解析。
        // Oracle 的 entityExpansionLimit 等属性名 Android 实现不支持，
        // 不硬编进来，靠预扫描 + 外部实体开关兜底。
        val features = linkedMapOf<String, Boolean>()
        features["FEATURE_SECURE_PROCESSING"] = trySetSecureProcessing(factory)
        features["ACCESS_EXTERNAL_DTD"] = runCatching {
            factory.setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "")
            true
        }.getOrDefault(false)
        features["ACCESS_EXTERNAL_SCHEMA"] = runCatching {
            factory.setAttribute("http://javax.xml.XMLConstants/property/accessExternalSchema", "")
            true
        }.getOrDefault(false)
        features["external-general-entities"] = runCatching {
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false)
            true
        }.getOrDefault(false)
        features["external-parameter-entities"] = runCatching {
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            true
        }.getOrDefault(false)
        features["load-external-dtd"] = runCatching {
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            true
        }.getOrDefault(false)
        // 逐项失败记 warning，防护失效时线上能排查（真机行为仍待用户验证）。
        features.filterValues { !it }.keys.forEach { name ->
            AppLog.w("EpgParser", "EPG 解析安全特性设置失败：$name（本机解析器不支持）")
        }
        AppLog.i("EpgParser", "EPG 解析安全特性：$features（ACCESS_EXTERNAL_DTD=\"\" 拦外部 DTD 拉取、不拒 DOCTYPE）")
        val builder = factory.newDocumentBuilder()
        val doc = builder.parse(InputSource(StringReader(xml)))

        val channelNames = mutableMapOf<String, String>()
        val channels = doc.getElementsByTagName("channel")
        for (i in 0 until channels.length) {
            val el = channels.item(i) as? Element ?: continue
            val id = el.getAttribute("id").trim()
            if (id.isEmpty()) continue
            val nameNodes = el.getElementsByTagName("display-name")
            val name = if (nameNodes.length > 0) nameNodes.item(0).textContent.trim() else id
            channelNames[id] = name
        }

        val programmes = mutableMapOf<String, MutableList<Programme>>()
        var totalProgrammes = 0
        val programmeNodes = doc.getElementsByTagName("programme")
        for (i in 0 until programmeNodes.length) {
            // D9-P2-4：节目数上限——超限截断并记日志（与 M3U 的 MAX_CHANNELS 同口径）。
            if (totalProgrammes >= MAX_PROGRAMMES) {
                AppLog.w(
                    "EpgParser",
                    "EPG 节目数 ${programmeNodes.length} 超上限 $MAX_PROGRAMMES，只保留前 $MAX_PROGRAMMES 条",
                )
                break
            }
            val el = programmeNodes.item(i) as? Element ?: continue
            val channel = el.getAttribute("channel").trim()
            val start = TimeUtils.parseXmltvTime(el.getAttribute("start")) ?: continue
            val stop = TimeUtils.parseXmltvTime(el.getAttribute("stop")) ?: continue
            if (stop <= start) continue // endAt <= startAt 的节目丢弃
            // 第 94 轮：剪枝（见 parse 注释）——过期节目不保留、也不占上限名额。
            if (stop <= pruneEndedBeforeMs) continue
            val titleNodes = el.getElementsByTagName("title")
            val title = if (titleNodes.length > 0) titleNodes.item(0).textContent.trim() else ""
            programmes.getOrPut(channel) { mutableListOf() }
                .add(Programme(channelId = channel, title = title, startAt = start, endAt = stop))
            totalProgrammes++
        }
        val sorted = programmes.mapValues { (_, list) -> list.sortedBy { it.startAt } }
        return EpgData(programmesByChannel = sorted, channelNames = channelNames)
    }

    /**
     * 归一化名字：去空白/连字符/下划线 + 小写。
     * 第 89 轮：手写逐字过滤代替 Regex replace——旧实现每次调用都要
     * 走正则匹配并分配中间字符串；分隔符集合与正则 `[\s\-_]` 一致
     *（空格/制表/换行/纵向制表/换页/回车/连字符/下划线）。
     */
    fun normalizeName(name: String): String {
        val sb = StringBuilder(name.length)
        for (ch in name) {
            if (ch == ' ' || ch == '\t' || ch == '\n' || ch == '\u000B' ||
                ch == '\u000C' || ch == '\r' || ch == '-' || ch == '_'
            ) {
                continue
            }
            sb.append(ch.lowercaseChar())
        }
        return sb.toString()
    }

    /**
     * 取某台的节目列表：tvg-id 精确（大小写不敏感；M3U 写 CCTV1、EPG 写 cctv1 时
     * 之前直接对不上）→ 归一化名字匹配。三处查找共用同一逻辑（P2-14）。
     * 第 89 轮：大小写不敏感 id 与归一化名字改查 EpgData 的懒建索引——
     * 旧实现每次查找都线性扫全部 channel 并逐条归一化台名，直播面板
     * 每行组合都要查 now/next，整表扫描反复发生；索引保持旧扫描的
     * 首次命中顺序，匹配结果不变。
     */
    private fun resolveProgrammes(data: EpgData, tvgId: String?, channelName: String): List<Programme>? {
        if (tvgId != null) {
            data.programmesByChannel[tvgId]?.let { return it }
            data.programmesByLowerId[tvgId.lowercase()]?.let { return it }
        }
        return data.programmesByNormalizedName[normalizeName(channelName)]
    }

    /** 正在播的节目（startAt <= now < endAt），先按 tvg-id 精确，对不上按归一化名字匹配。 */
    fun nowPlaying(data: EpgData, tvgId: String?, channelName: String, nowMs: Long): Programme? {
        val list = resolveProgrammes(data, tvgId, channelName) ?: return null
        return findNowPlaying(list, nowMs)
    }

    /** 稍后播的节目（下一档）。 */
    fun nextProgramme(data: EpgData, tvgId: String?, channelName: String, nowMs: Long): Programme? {
        val list = resolveProgrammes(data, tvgId, channelName) ?: return null
        return findNextProgramme(list, nowMs)
    }

    /**
     * 第 70 轮：节目列表按 startAt 排过序（parse 末尾 sortedBy），正在播/下一档
     * 用二分查找，不再每台每次线性扫全表（单台节目数上千时换台即卡一下）。
     * nowPlaying 的候选是“最后一个 startAt <= now 的节目”；它已播完时仍可能有
     * 更早开始、尚未播完的重叠节目，线性回扫兜底，语义与旧 firstOrNull 完全一致。
     */
    internal fun findNowPlaying(list: List<Programme>, nowMs: Long): Programme? {
        if (list.isEmpty()) return null
        val idx = list.binarySearchBy(nowMs) { it.startAt }
        val lastStart = if (idx >= 0) {
            var j = idx
            while (j + 1 < list.size && list[j + 1].startAt == nowMs) j++
            j
        } else {
            -idx - 2
        }
        if (lastStart < 0) return null // 全部节目都还没开始，不可能有正在播的
        val candidate = list[lastStart]
        if (nowMs < candidate.endAt) return candidate
        // 第 90 轮：回扫只扫到 lastStart 为止——其后的节目 startAt > now，
        // 不可能满足 startAt <= now，原来 firstOrNull 把未来节目也逐条
        // 白扫一遍（节目单空档期每行组合都要付这笔全表扫描）。回扫范围
        // 内仍取最早命中的一条，与旧语义完全一致。
        for (i in 0..lastStart) {
            val programme = list[i]
            if (nowMs < programme.endAt) return programme
        }
        return null
    }

    /** 第 70 轮：下一档 = 第一个 startAt > now 的节目，二分定位（startAt == now 的多条都跳过）。 */
    internal fun findNextProgramme(list: List<Programme>, nowMs: Long): Programme? {
        if (list.isEmpty()) return null
        val idx = list.binarySearchBy(nowMs) { it.startAt }
        val firstAfter = if (idx >= 0) {
            var j = idx
            while (j < list.size && list[j].startAt <= nowMs) j++
            j
        } else {
            -idx - 1
        }
        return list.getOrNull(firstAfter)
    }

    /** 某台全天节目单（EPG 弹窗用，按开始时间排序；先 tvg-id 精确，对不上按归一化名字匹配）。 */
    fun programmesFor(data: EpgData, tvgId: String?, channelName: String): List<Programme> {
        return resolveProgrammes(data, tvgId, channelName).orEmpty()
    }

    /**
     * 第 9 轮 D9-P1-1：数据里是否还有未播完的节目（任一 endAt > now）——
     * “新鲜数据”的判据，供 [isCacheFresh] 与 EpgRepository 的落盘/失败
     * 判定共用。实测 epg.xml 仍只覆盖昨天：拉回的过期文件解析成功、节目
     * 非空，旧实现只判非空就当成功落盘、全天无节目单且无任何失败信号；
     * 现在没有任何 endAt > now 的节目时按失败处理，不落盘、置 loadFailed。
     */
    fun hasFutureProgramme(data: EpgData, nowMs: Long): Boolean =
        // 第 90 轮：查懒算的 maxEndAt，不再每次全表扫描（见 EpgData.maxEndAt）。
        data.maxEndAt > nowMs

    /**
     * EPG 缓存新鲜判据（plan §4.3 / 天光 v2.2.20 教训）：
     * 不能只看文件日期，要看缓存里是否还有正在播的节目——没有就强制重拉，
     * 否则凌晨拉到昨天数据会整天无节目。
     */
    fun isCacheFresh(data: EpgData, cachedAtMs: Long, nowMs: Long, ttlMs: Long = 6 * 60 * 60 * 1000L): Boolean {
        if (nowMs - cachedAtMs > ttlMs) return false
        return hasFutureProgramme(data, nowMs)
    }
}
