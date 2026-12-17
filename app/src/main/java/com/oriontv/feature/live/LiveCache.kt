package com.oriontv.feature.live

import android.content.Context
import com.oriontv.data.api.ApiClient
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** M3U 落盘缓存（plan §5.4：`mytv_m3u_cache_<m3uUrl>`，TTL 7 天；M3U JSON 上限 5MB，与拉取上限对齐）。 */
@Serializable
data class M3uCache(
    val ts: Long,
    val channels: List<M3uParser.Channel>,
)

/** EPG 落盘缓存（plan §5.4：`mytv_epg_cache_<epgUrl>`，TTL 6 小时 + “仍有正在播节目”判据，3MB 上限）。 */
@Serializable
data class EpgCache(
    val ts: Long,
    val data: EpgParser.EpgData,
)

/** 缓存编解码（纯函数，可单测）。 */
object LiveCacheCodec {
    /**
     * M3U 缓存上限 5MB，与拉取上限（ApiClient.MAX_M3U_BYTES）对齐：
     * 之前拉取放 5MB、缓存只放 3MB，3–5MB 的源每次都重下、永无离线。
     * EPG 仍用 3MB（拉取也是 3MB，两处本来就一致）。
     */
    const val MAX_M3U_CACHE_BYTES = ApiClient.MAX_M3U_BYTES

    fun encodeM3u(cache: M3uCache, json: Json): String? =
        encodeCapped(json.encodeToString(cache), MAX_M3U_CACHE_BYTES)

    fun decodeM3u(text: String, json: Json): M3uCache? =
        runCatching { json.decodeFromString<M3uCache>(text) }.getOrNull()
            // 脏缓存（urls:[] 的频道）解码成功后 Channel.url 会崩溃：
            // 解码时直接滤掉 urls 为空的频道（url 本身也已改 firstOrNull 兜底）。
            // 第 97 轮：频道数同样封顶到解析上限——5MB 缓存里塞短频道可解出
            // 远超 MAX_CHANNELS 条，进内存列表/UI 与解析路径口径不一致。
            ?.let { cache ->
                cache.copy(
                    channels = cache.channels
                        .filter { it.urls.isNotEmpty() }
                        .take(M3uParser.MAX_CHANNELS),
                )
            }

    fun encodeEpg(cache: EpgCache, json: Json): String? =
        encodeCapped(json.encodeToString(cache), ApiClient.MAX_CACHE_BYTES)

    /**
     * 三轮闭环 R1：M3U/EPG 编码封顶共用一份（原两处各写一遍）。
     * UTF-8 字节数恒在 [字符数, 字符数×3] 区间（代理对 2 字符 4 字节，
     * 仍在区间内）：字符数已超上限必超、字符数×3 不超必不超，两种
     * 常见情形都不用把整份 MB 级文本再 toByteArray 复制一遍量字节，
     * 只有落在中间区间才精确量。
     */
    internal fun encodeCapped(text: String, maxBytes: Long): String? = when {
        text.length > maxBytes -> null
        text.length.toLong() * 3 <= maxBytes -> text
        else -> text.takeIf { it.toByteArray(Charsets.UTF_8).size <= maxBytes }
    }

    fun decodeEpg(text: String, json: Json): EpgCache? =
        runCatching { json.decodeFromString<EpgCache>(text) }.getOrNull()
            ?.let { cache ->
                // 三轮闭环 R1：第 97 轮给 M3U 缓存解码封了频道数，EPG
                // 缓存解码漏了同款口——3MB 里塞短节目可解出远超解析上限
                // MAX_PROGRAMMES 条，全进内存/索引与解析路径口径不一致。
                // 按原顺序截断到上限，被截空的台连台名一并去掉。
                val total = cache.data.programmesByChannel.values.sumOf { it.size }
                if (total <= EpgParser.MAX_PROGRAMMES) {
                    cache
                } else {
                    var budget = EpgParser.MAX_PROGRAMMES
                    val kept = LinkedHashMap<String, List<EpgParser.Programme>>()
                    for ((id, programmes) in cache.data.programmesByChannel) {
                        if (budget <= 0) break
                        val take = programmes.take(budget)
                        if (take.isNotEmpty()) {
                            kept[id] = take
                            budget -= take.size
                        }
                    }
                    cache.copy(
                        data = cache.data.copy(
                            programmesByChannel = kept,
                            channelNames = cache.data.channelNames.filterKeys { it in kept },
                        ),
                    )
                }
            }
}

/**
 * 直播缓存落盘（Context.filesDir 私有文件，与 plan §5.4 的键名一一对应，
 * 只是载体从 AsyncStorage 换成文件 + DataStore 混用会让键分散，故 M3U/EPG 这两个
 * 大 JSON 走文件；上次频道/收藏仍走 SettingsDataStore 的同名键）。
 */
@Singleton
class LiveCacheStore @Inject constructor(
    @ApplicationContext private val context: Context,
    private val json: Json,
) {
    private fun m3uFile(m3uUrl: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(m3uUrl.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(16)
        return File(context.filesDir, "m3u_cache_$digest.json")
    }

    private fun epgFile(): File = File(context.filesDir, "epg_cache.json")

    fun readM3uCache(m3uUrl: String): M3uCache? {
        val file = m3uFile(m3uUrl)
        // 第 97 轮：读侧同样封顶——写侧有 5MB 上限，读侧原来 file.readText()
        // 无上限，缓存文件一旦损坏/被写坏成超大文件，整份读进内存再解码
        // 可直接 OOM；超上限按无缓存处理、走网络重拉。
        val text = readCacheTextCapped(file, LiveCacheCodec.MAX_M3U_CACHE_BYTES) ?: return null
        return runCatching { LiveCacheCodec.decodeM3u(text, json) }.getOrNull()
    }

    fun saveM3uCache(m3uUrl: String, channels: List<M3uParser.Channel>) {
        val encoded = LiveCacheCodec.encodeM3u(
            M3uCache(ts = System.currentTimeMillis(), channels = channels),
            json,
        ) ?: return // 超 5MB 不落盘（与拉取上限对齐）
        val file = m3uFile(m3uUrl)
        // D6-P2-10：原子写（临时文件 + 重命名），写一半被杀也不留撕裂缓存。
        runCatching { writeTextAtomically(file, encoded) }
        // D-P2-14：换 m3u 地址后删掉旧地址的孤儿缓存文件（只留当前这一个）。
        runCatching { pruneStaleM3uCacheFiles(context.filesDir, keepFileName = file.name) }
    }

    fun readEpgCache(): EpgCache? {
        val file = epgFile()
        // 第 97 轮：读侧封顶与 M3U 同款（EPG 上限 3MB，见 readM3uCache）。
        val text = readCacheTextCapped(file, ApiClient.MAX_CACHE_BYTES) ?: return null
        return runCatching { LiveCacheCodec.decodeEpg(text, json) }.getOrNull()
    }

    fun saveEpgCache(data: EpgParser.EpgData) {
        val encoded = LiveCacheCodec.encodeEpg(
            EpgCache(ts = System.currentTimeMillis(), data = data),
            json,
        ) ?: return // 超 3MB 不落盘
        // D6-P2-10：原子写（临时文件 + 重命名），写一半被杀也不留撕裂缓存。
        runCatching { writeTextAtomically(epgFile(), encoded) }
        // D7-P2-6：EPG 保存时也跑 prune——writeTextAtomically 在写 tmp 与
        // 重命名之间被杀会留 epg_cache.json.tmp-* 孤儿，之前只在 M3U 保存时
        // 跑 prune 且只认 m3u_cache_ 前缀，EPG 的孤儿永无清理路径。
        runCatching { pruneStaleEpgCacheFiles(context.filesDir) }
    }
}

/**
 * 第 97 轮：封顶读缓存文件——文件不存在或超过 [maxBytes] 返回 null
 * （按无缓存处理），不把超大/损坏文件整份读进内存。纯函数，可单测。
 * 先查 length 再读：length 与实际读取之间文件被换大的竞态只剩同进程
 * 自己的原子写（写侧同上限），不构成实际风险。
 */
internal fun readCacheTextCapped(file: File, maxBytes: Long): String? {
    if (!file.exists() || file.length() > maxBytes) return null
    return runCatching { file.readText() }.getOrNull()
}

/**
 * 第 6 轮 D6-P2-10：原子写文本文件——先写同目录临时文件，再重命名覆盖目标；
 * 同目录 rename 在 Android/Linux 上是原子操作，写一半被杀时目标要么是旧的
 * 完整内容、要么是新的完整内容，永不出现半截文件。重命名失败时删临时文件
 * 并抛错（调用方 runCatching 吞掉，只丢一次缓存，不崩溃）。纯函数，可单测。
 */
internal fun writeTextAtomically(file: File, text: String) {
    val dir = file.parentFile ?: throw java.io.IOException("缓存文件无父目录：${file.path}")
    val tmp = File(dir, "${file.name}.tmp-${System.nanoTime()}")
    try {
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            throw java.io.IOException("缓存原子重命名失败：${tmp.path} -> ${file.path}")
        }
    } catch (e: Exception) {
        runCatching { tmp.delete() }
        throw e
    }
}

/**
 * 删掉除当前文件外的 `m3u_cache_*.json`（D-P2-14：换 m3u 地址后旧缓存文件
 * 永久残留），以及原子写崩溃后残留的 `m3u_cache_*.json.tmp-*` 临时文件。
 * 纯函数逻辑，可单测；其他文件不动。
 */
internal fun pruneStaleM3uCacheFiles(dir: File, keepFileName: String) {
    dir.listFiles { f ->
        f.isFile && f.name.startsWith("m3u_cache_") && f.name != keepFileName &&
            (f.name.endsWith(".json") || ".tmp-" in f.name)
    }?.forEach { runCatching { it.delete() } }
}

/**
 * 删掉原子写崩溃后残留的 `epg_cache.json.tmp-*` 临时文件（第 7 轮 D7-P2-6；
 * 与 [pruneStaleM3uCacheFiles] 同款，EPG 保存成功后跑）。当前 EPG 缓存
 * 文件本身（`epg_cache.json`）不在匹配范围内，不会被误删。
 * 纯函数逻辑，可单测；其他文件不动。
 */
internal fun pruneStaleEpgCacheFiles(dir: File) {
    dir.listFiles { f ->
        f.isFile && f.name.startsWith("epg_cache.json.tmp-")
    }?.forEach { runCatching { it.delete() } }
}
