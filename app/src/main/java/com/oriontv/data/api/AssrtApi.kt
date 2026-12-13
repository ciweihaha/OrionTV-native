package com.oriontv.data.api

import com.oriontv.feature.play.isSubtitleZip
import com.oriontv.feature.play.isSupportedSubtitleFile
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/** Assrt 在线搜字幕的一条搜索结果（搜索接口返回的 sub）。 */
data class AssrtSubtitle(
    /** 字幕组 id（查详情用）。 */
    val id: Int,
    /** 展示名（native_name / title / filename / videoname 依次取首个非空）。 */
    val name: String,
    /** 语言说明（lang 是字符串直接取，是对象取 desc；都没有为空串）。 */
    val lang: String,
)

/** Assrt 详情里可下载的一个字幕文件（filelist 的一项，或 sub 自身的 url）。 */
data class AssrtSubtitleFile(
    /** 所属字幕组 id。 */
    val id: Int,
    /** 文件名（f / filename / name，缺失时回落到组名）。 */
    val name: String,
    /** 下载地址（可能是 .zip 或直传字幕文件）。 */
    val url: String,
    /** 语言说明。 */
    val lang: String,
)

/**
 * Assrt 在线字幕（第 76 轮 v2.0.15）：射手网字幕搜索/详情/下载。
 * 接口与 FongMi SubtitleApi 同款：
 * - 搜索 `GET https://api.assrt.net/v1/sub/search?q={关键词}&cnt=15&pos=0&filelist=1&token={token}`
 * - 详情 `GET https://api.assrt.net/v1/sub/detail?id={id}&token={token}`
 * - 响应 `{"status":0,"sub":{"subs":[...]}}`；status 非 0 时 errmsg/message 是错误。
 * - **token 必填**：无 token 搜返回 `{"status":20001,"errmsg":"invalid token"}`。
 *   令牌存在设置里（SettingsDataStore.assrtToken），用户去 assrt.net 免费申请。
 * - 下载地址可能是 .zip（解压后挑第一个支持的字幕文件）或直传字幕文件。
 * 网络层只做单次请求（用户主动搜，失败直接报，不静默重试）；解析是纯函数，可单测。
 */
@Singleton
class AssrtApi @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val json: Json,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    companion object {
        const val SEARCH_URL = "https://api.assrt.net/v1/sub/search"
        const val DETAIL_URL = "https://api.assrt.net/v1/sub/detail"
        const val SEARCH_COUNT = 15
        /** 单次请求超时（毫秒）；在线搜字幕是用户主动操作，15 秒够用。 */
        const val REQUEST_TIMEOUT_MS = 15_000L
        /** Assrt JSON 响应上限，与 MoonTV 接口共用 2MB 上限。 */
        const val MAX_RESPONSE_BYTES = ApiClient.MAX_BODY_BYTES
        /** 字幕下载与解压后单文件上限：正常字幕远小于此，超限按异常源处理。 */
        const val MAX_SUBTITLE_BYTES = 20L * 1024 * 1024

        /**
         * 搜索响应解析（可单测）：status 非 0 抛 IOException（errmsg/message）；
         * 只留 id>0 且有文件（无 filelist 时认为有文件，有 filelist 时至少一项
         * 是可下载字幕或 zip）；展示名按 native_name/title/filename/videoname 取首个非空。
         */
        fun parseSearchResponse(json: Json, text: String): List<AssrtSubtitle> {
            val root = json.parseToJsonElement(text).jsonObject
            checkStatus(root)
            val subs = root["sub"]?.jsonObject?.get("subs")?.jsonArray ?: return emptyList()
            return subs.mapNotNull { element ->
                val obj = element.jsonObject
                val id = obj["id"]?.jsonPrimitive?.intOrNull ?: 0
                if (id <= 0) return@mapNotNull null
                val files = obj["filelist"]?.jsonArray
                if (files != null && files.none { file ->
                        val fileObj = file.jsonObject
                        val fileUrl = fileObj["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        listOf("f", "filename", "name").any { key ->
                            isDownloadableSubtitle(
                                fileObj[key]?.jsonPrimitive?.contentOrNull.orEmpty(),
                                fileUrl,
                            )
                        }
                    }) {
                    return@mapNotNull null
                }
                AssrtSubtitle(
                    id = id,
                    name = firstNonBlank(
                        obj["native_name"]?.jsonPrimitive?.contentOrNull,
                        obj["title"]?.jsonPrimitive?.contentOrNull,
                        obj["filename"]?.jsonPrimitive?.contentOrNull,
                        obj["videoname"]?.jsonPrimitive?.contentOrNull,
                    ),
                    lang = parseLang(obj["lang"]),
                )
            }
        }

        /**
         * 详情响应解析（可单测）：每个 sub 的 filelist 逐项成文件（只留可下载的
         * 字幕或 zip）；无 filelist 时回落到 sub 自身的 url（可下载才留）。
         * 空结果抛 IOException（“没有可下载的字幕文件”）。
         */
        fun parseDetailResponse(json: Json, text: String): List<AssrtSubtitleFile> {
            val root = json.parseToJsonElement(text).jsonObject
            checkStatus(root)
            val subs = root["sub"]?.jsonObject?.get("subs")?.jsonArray ?: return emptyList()
            val items = mutableListOf<AssrtSubtitleFile>()
            for (element in subs) {
                val obj = element.jsonObject
                val id = obj["id"]?.jsonPrimitive?.intOrNull ?: 0
                val lang = parseLang(obj["lang"])
                val fallbackName = firstNonBlank(
                    obj["filename"]?.jsonPrimitive?.contentOrNull,
                    obj["native_name"]?.jsonPrimitive?.contentOrNull,
                    obj["title"]?.jsonPrimitive?.contentOrNull,
                    obj["videoname"]?.jsonPrimitive?.contentOrNull,
                )
                val files = obj["filelist"]?.jsonArray
                if (files != null) {
                    for (fileElement in files) {
                        val fileObj = fileElement.jsonObject
                        val name = firstNonBlank(
                            fileObj["f"]?.jsonPrimitive?.contentOrNull,
                            fileObj["filename"]?.jsonPrimitive?.contentOrNull,
                            fileObj["name"]?.jsonPrimitive?.contentOrNull,
                            fallbackName,
                        )
                        val url = fileObj["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (url.isNotBlank() && isDownloadableSubtitle(name, url)) {
                            items.add(
                                AssrtSubtitleFile(
                                    id,
                                    name.ifBlank { urlPathName(url) },
                                    url,
                                    lang,
                                ),
                            )
                        }
                    }
                }
                if (files == null) {
                    val url = obj["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (url.isNotBlank() && isDownloadableSubtitle(fallbackName, url)) {
                        items.add(
                            AssrtSubtitleFile(
                                id,
                                fallbackName.ifBlank { urlPathName(url) },
                                url,
                                lang,
                            ),
                        )
                    }
                }
            }
            if (items.isEmpty()) throw IOException("没有可下载的字幕文件")
            return items
        }

        /** status 非 0 抛错（errmsg/message 为空时用 status 码）。 */
        private fun checkStatus(root: JsonObject) {
            val status = root["status"]?.jsonPrimitive?.intOrNull ?: -1
            if (status != 0) {
                val message = root["errmsg"]?.jsonPrimitive?.contentOrNull
                    ?: root["message"]?.jsonPrimitive?.contentOrNull
                throw IOException(message?.trim()?.takeIf { it.isNotEmpty() } ?: "字幕服务错误（$status）")
            }
        }

        /** lang 可能是字符串或对象（取 desc）；都没有为空串。 */
        private fun parseLang(element: kotlinx.serialization.json.JsonElement?): String {
            if (element == null) return ""
            return try {
                when (element) {
                    is kotlinx.serialization.json.JsonPrimitive ->
                        element.contentOrNull?.trim().orEmpty()
                    is JsonObject ->
                        element["desc"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    else -> ""
                }
            } catch (_: Exception) {
                ""
            }
        }

        private fun firstNonBlank(vararg values: String?): String {
            for (value in values) {
                if (!value.isNullOrBlank()) return value.trim()
            }
            return ""
        }

        /**
         * 文件是否可下载（可单测）：直传字幕与 .zip 压缩包都算可下载。
         * Assrt 的 filelist 既可能给字幕文件名、也可能给 zip 名；下载地址
         * 本身带 .zip/.srt 等扩展名时同样认，避免 zip 字幕在解析层被滤掉、
         * 后面的解压逻辑永远走不到。
         */
        internal fun isDownloadableSubtitle(name: String, url: String): Boolean {
            val urlName = urlPathName(url)
            return isSupportedSubtitleFile(name) || isSubtitleZip(name) ||
                isSupportedSubtitleFile(urlName) || isSubtitleZip(urlName)
        }

        /** 落盘文件名（可单测）：优先接口文件名，其次下载地址文件名，最后回落 .srt。 */
        internal fun downloadFileName(file: AssrtSubtitleFile): String {
            val byName = safeBaseName(file.name)
            if (isSupportedSubtitleFile(byName) || isSubtitleZip(byName)) return byName
            val byUrl = urlPathName(file.url)
            if (isSupportedSubtitleFile(byUrl) || isSubtitleZip(byUrl)) return byUrl
            return "subtitle.srt"
        }

        /** 只留路径最后一段，避免接口文件名或 zip 条目名把文件写到缓存目录外。 */
        internal fun safeBaseName(name: String): String =
            name.substringAfterLast('/').substringAfterLast('\\').trim()

        /** 下载地址路径的文件名（去掉查询串/片段）。 */
        internal fun urlPathName(url: String): String =
            safeBaseName(url.substringBefore('?').substringBefore('#'))

        /** zip 魔数（可单测）：本地文件头、空包与分卷头都认。 */
        internal fun hasZipMagic(bytes: ByteArray): Boolean {
            if (bytes.size < 4) return false
            if (bytes[0] != 0x50.toByte() || bytes[1] != 0x4B.toByte()) return false
            return (bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()) ||
                (bytes[2] == 0x05.toByte() && bytes[3] == 0x06.toByte()) ||
                (bytes[2] == 0x07.toByte() && bytes[3] == 0x08.toByte())
        }
    }

    /** 在线搜字幕（关键词→结果列表）；token 为空时直接抛错，不发请求。 */
    suspend fun search(keyword: String, token: String): List<AssrtSubtitle> {
        if (token.isBlank()) throw IOException("请先在字幕设置里填写 Assrt 令牌（assrt.net 免费申请）")
        val url = "$SEARCH_URL?q=${java.net.URLEncoder.encode(keyword, "UTF-8")}" +
            "&cnt=$SEARCH_COUNT&pos=0&filelist=1&token=${java.net.URLEncoder.encode(token, "UTF-8")}"
        val text = getText(url)
        return parseSearchResponse(json, text)
    }

    /** 查详情（字幕组 id → 可下载的文件列表）。 */
    suspend fun detail(id: Int, token: String): List<AssrtSubtitleFile> {
        if (token.isBlank()) throw IOException("请先在字幕设置里填写 Assrt 令牌（assrt.net 免费申请）")
        val url = "$DETAIL_URL?id=$id&token=${java.net.URLEncoder.encode(token, "UTF-8")}"
        val text = getText(url)
        return parseDetailResponse(json, text)
    }

    /** 按 Assrt 超时分档复用的客户端（与 MoonTV/Agg 的分档缓存同款，避免每次请求现建）。 */
    private val timeoutClient: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .connectTimeout(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    /**
     * 下载字幕文件到 [destDir]：直传字幕文件直接落盘；.zip 解压后挑第一个支持的
     * 字幕文件落盘（其余丢弃）。返回落盘的字幕文件。下载失败/zip 里无字幕抛 IOException。
     *
     * 第 91 轮：响应统一走可取消执行 + use 关闭，JSON 与下载体都封顶；
     * 下载先落临时文件，zip 按文件名/地址/魔数三路判定，失败或取消时
     * 不把半截文件留给播放器。
     */
    suspend fun downloadToFile(file: AssrtSubtitleFile, destDir: File): File =
        withContext(ioDispatcher) {
            if (!destDir.exists() && !destDir.mkdirs() && !destDir.exists()) {
                throw IOException("无法创建字幕缓存目录")
            }
            val request = Request.Builder().url(file.url).build()
            val downloadName = downloadFileName(file)
            val tempFile = File(destDir, ".assrt-download-${System.nanoTime()}.tmp")
            try {
                timeoutClient.newCall(request).executeCancellable().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("字幕下载失败（HTTP ${response.code}）")
                    }
                    val body = response.body ?: throw IOException("字幕下载失败（空响应）")
                    val declared = response.header("Content-Length")?.toLongOrNull()
                    if (declared != null && declared > MAX_SUBTITLE_BYTES) {
                        throw BodyTooLargeException("字幕文件过大（超过 20MB）")
                    }
                    body.byteStream().use { input ->
                        FileOutputStream(tempFile).use { output ->
                            copyStreamCapped(input, output, MAX_SUBTITLE_BYTES) {
                                runCatching { body.close() }
                            }
                        }
                    }
                }
                if (isSubtitleZip(downloadName) || isSubtitleZip(urlPathName(file.url)) ||
                    hasZipMagic(tempFile)
                ) {
                    extractFirstSubtitle(tempFile, destDir, MAX_SUBTITLE_BYTES)
                        ?: throw IOException("压缩包里没有可用的字幕文件")
                } else {
                    val destFile = File(destDir, downloadName)
                    moveFileReplacing(tempFile, destFile)
                    destFile
                }
            } finally {
                runCatching { tempFile.delete() }
            }
        }

    /**
     * 解压 zip，返回第一个支持的字幕文件（按扩展名）；没有返回 null。
     * 解压先落临时文件并封顶，成功才改名到最终文件名；超限/取消时
     * 删掉半截文件并原样抛出。
     */
    internal suspend fun extractFirstSubtitle(
        zipFile: File,
        destDir: File,
        maxBytes: Long = MAX_SUBTITLE_BYTES,
    ): File? {
        ZipInputStream(zipFile.inputStream().buffered()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                currentCoroutineContext().ensureActive()
                if (!entry.isDirectory) {
                    val name = safeBaseName(entry.name)
                    if (isSupportedSubtitleFile(name)) {
                        val tempOut = File(destDir, ".assrt-extract-${System.nanoTime()}.tmp")
                        try {
                            FileOutputStream(tempOut).use { output ->
                                copyStreamCapped(zip, output, maxBytes)
                            }
                            val outFile = File(destDir, name)
                            moveFileReplacing(tempOut, outFile)
                            return outFile
                        } catch (e: Exception) {
                            runCatching { tempOut.delete() }
                            throw e
                        }
                    }
                }
                entry = zip.nextEntry
            }
        }
        return null
    }

    private suspend fun getText(url: String): String = withContext(ioDispatcher) {
        val request = Request.Builder().url(url).build()
        timeoutClient.newCall(request).executeCancellable().use { response ->
            if (!response.isSuccessful) {
                throw IOException("字幕服务请求失败（HTTP ${response.code}）")
            }
            response.body ?: throw IOException("字幕服务返回空响应")
            String(readBodyBytesLimited(response, MAX_RESPONSE_BYTES), Charsets.UTF_8)
        }
    }

    private fun hasZipMagic(file: File): Boolean {
        if (!file.isFile || file.length() < 4) return false
        val header = ByteArray(4)
        val read = file.inputStream().use { input -> input.read(header) }
        return read == header.size && hasZipMagic(header)
    }

    private fun moveFileReplacing(source: File, dest: File) {
        if (dest.exists() && !dest.delete()) {
            throw IOException("无法替换字幕文件：${dest.name}")
        }
        if (!source.renameTo(dest)) {
            throw IOException("无法保存字幕文件：${dest.name}")
        }
    }

    /**
     * 可取消的封顶复制（可单测）：逐块检查取消，网络读取消时由
     * [closeOnCancel] 关响应体中断阻塞读；累计超限抛 [BodyTooLargeException]。
     */
    internal suspend fun copyStreamCapped(
        input: InputStream,
        output: OutputStream,
        limitBytes: Long,
        closeOnCancel: () -> Unit = {},
    ): Long = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { runCatching { closeOnCancel() } }
        try {
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                if (!cont.isActive) throw CancellationException("字幕下载已取消")
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > limitBytes) {
                    throw BodyTooLargeException("字幕文件过大（超过 ${limitBytes / 1024 / 1024}MB）")
                }
                output.write(buffer, 0, read)
            }
            if (cont.isActive) cont.resume(total)
        } catch (e: Exception) {
            if (cont.isCancelled) {
                cont.resumeWithException(
                    e as? CancellationException
                        ?: CancellationException("字幕下载已取消").apply { initCause(e) },
                )
            } else {
                cont.resumeWithException(e)
            }
        }
    }
}
