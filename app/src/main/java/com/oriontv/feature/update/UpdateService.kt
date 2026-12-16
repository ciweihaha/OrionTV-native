package com.oriontv.feature.update

import java.security.MessageDigest

/**
 * 更新服务骨架（plan §5.1）：下载地址客户端拼
 * `https://dl.ciweihaha.dpdns.org/orionTV.{version}.apk`；
 * 下载后强制校验 `<url>.sha256`（支持 `hash  filename` 或纯 hash 两种格式），
 * 不匹配拒绝安装。下载/校验/安装流程见 [UpdateDownloader] 与 [UpdateViewModel]。
 */
object UpdateService {
    /** 第 90 轮：空白分隔 Regex 只编一次，不再每次解析 .sha256 现编。 */
    private val WHITESPACE_REGEX = Regex("\\s+")

    /** 冷启动静默检查间隔 12 小时（plan §5.6：须等 lastCheckTime 读回后再算）。 */
    const val SILENT_CHECK_INTERVAL_MS = 12 * 60 * 60 * 1000L

    /**
     * 下载地址：带 `?v=$version` 破缓存——R2/下载端点有 4 小时缓存，
     * 不带版本参数会拿到旧版 APK（1.7.2 教训）。
     */
    fun downloadUrl(version: String): String = "https://dl.ciweihaha.dpdns.org/orionTV.$version.apk?v=$version"

    fun sha256Url(version: String): String = "https://dl.ciweihaha.dpdns.org/orionTV.$version.apk.sha256?v=$version"

    /**
     * 第 93 轮：GitHub Release 资产回落地址——dl 子域名曾随旧域名 ciweihaha.win
     * 过期不可达（2026-12-14 实测；第 95 轮主路已迁 ciweihaha.dpdns.org），主下载/校验地址失败时改走
     * Release 同名资产（orionTV.<版本>.apk 与 .apk.sha256，工作流出包
     * 时一并发布，v2.0.34 资产已核对）。国内直连 GitHub 可能慢，只作
     * 回落、不作主路；新域名定下来后主路仍走自有域名。
     */
    fun githubDownloadUrl(version: String): String =
        "https://github.com/ciweihaha/OrionTV-native/releases/download/v$version/orionTV.$version.apk"

    fun githubSha256Url(version: String): String =
        "https://github.com/ciweihaha/OrionTV-native/releases/download/v$version/orionTV.$version.apk.sha256"

    /**
     * 第 96 轮：国内镜像回落——dl 主源服务端未迁仍 404（2026-12-16
     * 实测），而 GitHub 直连从家里网络慢/打不开；ghfast.top 是已知的
     * 国内快镜像（云电脑在用），回落顺序 dl → ghfast 镜像 → GitHub
     * 直连。镜像只转发 Release 资产，下载后仍强制 SHA-256 校验，
     * 镜像给错包会被校验拦下并继续回落直连。
     */
    fun mirrorDownloadUrl(version: String): String =
        "https://ghfast.top/${githubDownloadUrl(version)}"

    fun mirrorSha256Url(version: String): String =
        "https://ghfast.top/${githubSha256Url(version)}"

    /** 是否到了静默检查时间（上次检查距今 >= 12 小时；从未检查过返回 true）。 */
    fun shouldCheckNow(lastCheckTimeMs: Long, nowMs: Long = System.currentTimeMillis()): Boolean =
        lastCheckTimeMs <= 0L || nowMs - lastCheckTimeMs >= SILENT_CHECK_INTERVAL_MS

    /** 该版本是否已被用户跳过。 */
    fun isSkippedVersion(version: String, skipVersion: String): Boolean =
        skipVersion.isNotBlank() && version == skipVersion

    /** 解析 .sha256 文件内容：支持 `hash  filename` 或纯 hash 两种格式；去 BOM。 */
    fun parseSha256File(content: String): String? {
        // 有的 .sha256 带 UTF-8 BOM（\uFEFF），trim 去不掉，先去 BOM 再 trim。
        val trimmed = content.trimStart('\uFEFF').trim()
        if (trimmed.isEmpty()) return null
        val firstToken = trimmed.split(WHITESPACE_REGEX).firstOrNull().orEmpty()
        return firstToken.ifEmpty { null }
    }

    /** 计算字节数组的 SHA-256（小写十六进制）。 */
    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}
