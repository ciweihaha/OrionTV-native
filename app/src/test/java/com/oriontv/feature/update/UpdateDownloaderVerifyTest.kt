package com.oriontv.feature.update

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/** downloadAndVerify 测试（第 4 轮 P1-9/P2-15）：先取哈希再下载，哈希失败不删旧文件。 */
class UpdateDownloaderVerifyTest {

    private val apkBytes = "fake-apk-bytes".toByteArray()

    private fun clientFor(
        sha256Status: Int,
        apkCalls: AtomicInteger,
        sha256Calls: AtomicInteger,
    ): OkHttpClient {
        val expected = UpdateService.sha256Hex(apkBytes)
        return OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val url = request.url.toString()
            when {
                url.contains(".sha256") -> {
                    sha256Calls.incrementAndGet()
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                        .code(sha256Status).message("test")
                        .body("$expected  orionTV.2.0.0.apk".toResponseBody("text/plain".toMediaTypeOrNull()))
                        .build()
                }
                request.method == "HEAD" -> {
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                        .code(200).message("OK")
                        .header("Content-Length", apkBytes.size.toString())
                        .body("".toResponseBody(null))
                        .build()
                }
                else -> {
                    apkCalls.incrementAndGet()
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                        .code(200).message("OK")
                        .body(apkBytes.toResponseBody("application/vnd.android.package-archive".toMediaTypeOrNull()))
                        .build()
                }
            }
        }.build()
    }

    @Test
    fun `hash failure does not delete existing file and does not download`() {
        val dir = Files.createTempDirectory("oriontv-verify-test").toFile()
        try {
            val apkCalls = AtomicInteger(0)
            val sha256Calls = AtomicInteger(0)
            val downloader = UpdateDownloader(
                clientFor(sha256Status = 500, apkCalls, sha256Calls),
                Dispatchers.Unconfined,
            )
            val dest = File(dir, "OrionTV_v9999999999999.apk").apply { writeText("old-download") }
            assertThrows(UpdateDownloadException::class.java) {
                runBlocking { downloader.downloadAndVerify("2.0.0", dest) }
            }
            assertEquals(0, apkCalls.get())
            assertTrue(sha256Calls.get() >= 1)
            // 已下载文件还在（哈希失败不删）。
            assertTrue(dest.exists())
            assertEquals("old-download", dest.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `download falls back to mirror when primary sha fails`() {
        // 第 93 轮：dl 主路校验地址 404（域名过期）时改走回落的
        // .sha256 + APK 一对，主路 APK 不再白等重试。
        // 第 96 轮：回落先走 ghfast 国内镜像，镜像通就不碰 GitHub 直连。
        val dir = Files.createTempDirectory("oriontv-verify-github-test").toFile()
        try {
            val expected = UpdateService.sha256Hex(apkBytes)
            val seenHosts = mutableListOf<String>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                seenHosts += request.url.host
                when {
                    request.url.host == "dl.ciweihaha.dpdns.org" ->
                        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                            .code(404).message("test")
                            .body("".toResponseBody(null)).build()
                    request.url.toString().contains(".sha256") ->
                        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                            .code(200).message("OK")
                            .body("$expected  orionTV.2.0.0.apk".toResponseBody("text/plain".toMediaTypeOrNull()))
                            .build()
                    request.method == "HEAD" ->
                        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                            .code(200).message("OK")
                            .header("Content-Length", apkBytes.size.toString())
                            .body("".toResponseBody(null)).build()
                    else ->
                        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                            .code(200).message("OK")
                            .body(apkBytes.toResponseBody("application/vnd.android.package-archive".toMediaTypeOrNull()))
                            .build()
                }
            }.build()
            val downloader = UpdateDownloader(client, Dispatchers.Unconfined)
            val dest = File(dir, "OrionTV_v2.0.0.apk")
            val result = runBlocking { downloader.downloadAndVerify("2.0.0", dest) }
            assertEquals(dest, result)
            assertTrue(dest.readBytes().contentEquals(apkBytes))
            // 主路只碰了校验地址一次，校验+下载全走 ghfast 镜像。
            assertEquals(1, seenHosts.count { it == "dl.ciweihaha.dpdns.org" })
            assertTrue(seenHosts.count { it == "ghfast.top" } >= 2)
            assertEquals(0, seenHosts.count { it == "github.com" })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `download falls back to github when primary and mirror fail`() {
        // 第 96 轮：dl 与 ghfast 镜像全 404（校验+下载都挂）时，
        // 最后回落 GitHub 直连的 .sha256 + APK。
        val dir = Files.createTempDirectory("oriontv-verify-mirror-github-test").toFile()
        try {
            val expected = UpdateService.sha256Hex(apkBytes)
            val seenHosts = mutableListOf<String>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                seenHosts += request.url.host
                when {
                    request.url.host == "dl.ciweihaha.dpdns.org" ||
                        request.url.host == "ghfast.top" ->
                        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                            .code(404).message("test")
                            .body("".toResponseBody(null)).build()
                    request.url.toString().contains(".sha256") ->
                        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                            .code(200).message("OK")
                            .body("$expected  orionTV.2.0.0.apk".toResponseBody("text/plain".toMediaTypeOrNull()))
                            .build()
                    else ->
                        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                            .code(200).message("OK")
                            .body(apkBytes.toResponseBody("application/vnd.android.package-archive".toMediaTypeOrNull()))
                            .build()
                }
            }.build()
            val downloader = UpdateDownloader(client, Dispatchers.Unconfined)
            val dest = File(dir, "OrionTV_v2.0.0.apk")
            val result = runBlocking { downloader.downloadAndVerify("2.0.0", dest) }
            assertEquals(dest, result)
            assertTrue(dest.readBytes().contentEquals(apkBytes))
            assertEquals(1, seenHosts.count { it == "dl.ciweihaha.dpdns.org" })
            assertTrue(seenHosts.count { it == "ghfast.top" } >= 2)
            assertTrue(seenHosts.count { it == "github.com" } >= 2)
        } finally {
            dir.deleteRecursively()
        }
    }

    /** 只计数、不改调度：把分派次数记下来，实际执行仍走被包的 dispatcher。 */
    private class CountingDispatcher(
        private val delegate: CoroutineDispatcher,
    ) : CoroutineDispatcher() {
        val dispatchCount = AtomicInteger(0)
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            dispatchCount.incrementAndGet()
            delegate.dispatch(context, block)
        }
    }

    @Test
    fun `downloadAndVerify dispatches verify and cleanup to io dispatcher`() {
        // B15-P2-1：downloadAndVerify 里 verifySha256（整包文件读）与
        // cleanOldApkFiles 曾在调用方线程跑（startDownload 是主线程）；
        // 现包进 withContext(ioDispatcher)。成功路径的 IO 分派共 4 次——
        // 取哈希 1 次、下载 async 1 次、校验 1 次、清旧包 1 次；HEAD 预检
        // 的 withContext 与下载体同处 IO 线程、走快速路径不另分派；取消挂钩
        // 是 SCC 同步注册、不派发新协程（jewel PR #24 后监听 launch 已取消）。
        // 修前实测 2 次（取哈希 + 下载 async），差值恰好为 2，改动前后各实测一次确认。
        val dir = Files.createTempDirectory("oriontv-verify-io-test").toFile()
        try {
            val apkCalls = AtomicInteger(0)
            val sha256Calls = AtomicInteger(0)
            // 被包 dispatcher 用真 IO（Unconfined 不能被包起来分派，
            // 会抛 UnsupportedOperationException）。
            val io = CountingDispatcher(Dispatchers.IO)
            val downloader = UpdateDownloader(
                clientFor(sha256Status = 200, apkCalls, sha256Calls),
                io,
            )
            val now = System.currentTimeMillis()
            File(dir, "OrionTV_v1.apk").apply {
                writeText("old1")
                setLastModified(now - 20_000L)
            }
            File(dir, "OrionTV_v2.apk").apply {
                writeText("old2")
                setLastModified(now - 10_000L)
            }
            val dest = File(dir, "OrionTV_v9999999999999.apk")
            val result = runBlocking { downloader.downloadAndVerify("2.0.0", dest) }
            assertEquals(dest, result)
            assertEquals(1, sha256Calls.get())
            assertEquals(1, apkCalls.get())
            assertTrue(dest.readBytes().contentEquals(apkBytes))
            // 校验通过后清理：新文件 + 最新 1 个旧包，v1 被删。
            assertTrue(File(dir, "OrionTV_v2.apk").exists())
            assertFalse(File(dir, "OrionTV_v1.apk").exists())
            assertEquals(4, io.dispatchCount.get())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `hash first then download and old apks cleaned after success`() {
        val dir = Files.createTempDirectory("oriontv-verify-test").toFile()
        try {
            val apkCalls = AtomicInteger(0)
            val sha256Calls = AtomicInteger(0)
            val downloader = UpdateDownloader(
                clientFor(sha256Status = 200, apkCalls, sha256Calls),
                Dispatchers.Unconfined,
            )
            // 第 5 轮 CI 跟进：v1/v2 连续创建，在快机器上 lastModified 会打平
            //（毫秒精度），必须显式摆 mtime，否则清理结果取决于 listFiles()
            // 的未定义顺序、CI 飘红。
            val now = System.currentTimeMillis()
            File(dir, "OrionTV_v1.apk").apply {
                writeText("old1")
                setLastModified(now - 20_000L)
            }
            File(dir, "OrionTV_v2.apk").apply {
                writeText("old2")
                setLastModified(now - 10_000L)
            }
            val dest = File(dir, "OrionTV_v9999999999999.apk")
            val result = runBlocking { downloader.downloadAndVerify("2.0.0", dest) }
            assertEquals(dest, result)
            assertEquals(1, sha256Calls.get())
            assertEquals(1, apkCalls.get())
            assertTrue(dest.readBytes().contentEquals(apkBytes))
            // 校验通过后清理：新文件 + 最新 1 个旧包，v1 被删。
            assertTrue(File(dir, "OrionTV_v2.apk").exists())
            assertFalse(File(dir, "OrionTV_v1.apk").exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
