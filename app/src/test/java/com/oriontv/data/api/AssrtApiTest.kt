package com.oriontv.data.api

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Assrt 在线字幕解析单测（第 76 轮 v2.0.15）：只测纯解析函数，不发网络请求。
 * 响应结构照 FongMi AssrtResponse：{"status":0,"sub":{"subs":[...]}}，
 * lang 可能是字符串或对象（取 desc）。
 */
class AssrtApiTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val api = AssrtApi(OkHttpClient(), json)

    @Test
    fun `parseSearchResponse maps subs and skips invalid ones`() {
        val text = """
            {"status":0,"sub":{"subs":[
              {"id":123,"native_name":"哪吒之魔童闹海.2025.简体.srt","lang":{"desc":"简体中文"},
               "filelist":[{"f":"nezha.srt","url":"https://example.com/1.srt"}]},
              {"id":0,"native_name":"无效","lang":"简体"},
              {"id":456,"title":"流浪地球","lang":"简体中文",
               "filelist":[{"f":"readme.txt","url":"https://example.com/readme.txt"}]},
              {"id":789,"videoname":"孤注一掷","lang":"简体中文"}
            ]}}
        """.trimIndent()
        val results = AssrtApi.parseSearchResponse(json, text)
        // id=0 跳过；id=456 的 filelist 全是不支持的扩展名，跳过；
        // id=789 无 filelist，认为有文件，保留。
        assertEquals(2, results.size)
        assertEquals(123, results[0].id)
        assertEquals("哪吒之魔童闹海.2025.简体.srt", results[0].name)
        assertEquals("简体中文", results[0].lang)
        assertEquals(789, results[1].id)
        assertEquals("孤注一掷", results[1].name)
    }

    @Test
    fun `parseSearchResponse throws on non-zero status`() {
        val text = """{"status":20001,"errmsg":"invalid token"}"""
        val error = assertThrows(IOException::class.java) {
            AssrtApi.parseSearchResponse(json, text)
        }
        assertEquals("invalid token", error.message)
    }

    @Test
    fun `parseDetailResponse maps filelist and falls back to sub url`() {
        val text = """
            {"status":0,"sub":{"subs":[
              {"id":123,"native_name":"哪吒.srt","lang":"简体中文",
               "filelist":[
                 {"f":"nezha.chs.srt","url":"https://example.com/a.srt"},
                 {"f":"nezha.cht.ass","url":"https://example.com/b.ass"},
                 {"f":"cover.jpg","url":"https://example.com/c.jpg"}
               ]},
              {"id":456,"filename":"solo.srt","url":"https://example.com/solo.srt","lang":"简体中文"}
            ]}}
        """.trimIndent()
        val files = AssrtApi.parseDetailResponse(json, text)
        // jpg 过滤掉；无 filelist 的 solo 回落到自身 url。
        assertEquals(3, files.size)
        assertEquals("nezha.chs.srt", files[0].name)
        assertEquals("https://example.com/a.srt", files[0].url)
        assertEquals("nezha.cht.ass", files[1].name)
        assertEquals("solo.srt", files[2].name)
        assertEquals("https://example.com/solo.srt", files[2].url)
    }

    @Test
    fun `parseDetailResponse throws when no downloadable subtitle`() {
        val text = """{"status":0,"sub":{"subs":[{"id":1,"native_name":"x","filelist":[{"f":"a.jpg","url":"https://example.com/a.jpg"}]}]}}"""
        assertThrows(IOException::class.java) {
            AssrtApi.parseDetailResponse(json, text)
        }
    }

    @Test
    fun `parseSearchResponse tolerates missing sub`() {
        val text = """{"status":0}"""
        assertTrue(AssrtApi.parseSearchResponse(json, text).isEmpty())
    }

    @Test
    fun `parseSearchResponse keeps zip-only subtitle group`() {
        val text = """
            {"status":0,"sub":{"subs":[
              {"id":321,"native_name":"压缩包字幕","lang":"简体中文",
               "filelist":[{"f":"subs.zip","url":"https://example.com/subs.zip"}]}
            ]}}
        """.trimIndent()
        val results = AssrtApi.parseSearchResponse(json, text)
        assertEquals(1, results.size)
        assertEquals(321, results[0].id)
    }

    @Test
    fun `parseDetailResponse keeps zip files and url-derived subtitle names`() {
        val text = """
            {"status":0,"sub":{"subs":[
              {"id":321,"native_name":"压缩包字幕","lang":"简体中文",
               "filelist":[
                 {"f":"subs.zip","url":"https://example.com/download?id=1"},
                 {"f":"movie.srt","url":"https://example.com/movie.zip?token=abc"}
               ]},
              {"id":654,"url":"https://example.com/solo.ass?token=abc","lang":"简体中文"}
            ]}}
        """.trimIndent()
        val files = AssrtApi.parseDetailResponse(json, text)
        assertEquals(3, files.size)
        assertEquals("subs.zip", files[0].name)
        assertEquals("movie.srt", files[1].name)
        assertEquals("solo.ass", files[2].name)
    }

    @Test
    fun `downloadFileName and zip magic recognize downloadable subtitles`() {
        assertEquals(
            "subs.zip",
            AssrtApi.downloadFileName(
                AssrtSubtitleFile(1, "../subs.zip", "https://example.com/download", ""),
            ),
        )
        assertEquals(
            "movie.ass",
            AssrtApi.downloadFileName(
                AssrtSubtitleFile(1, "movie", "https://example.com/movie.ass?token=abc", ""),
            ),
        )
        assertTrue(AssrtApi.hasZipMagic(byteArrayOf(0x50, 0x4B, 0x03, 0x04)))
        assertFalse(AssrtApi.hasZipMagic("not zip".toByteArray()))
    }

    @Test
    fun `extractFirstSubtitle extracts first supported subtitle`() = runBlocking {
        val dir = Files.createTempDirectory("assrt-test").toFile()
        try {
            val zip = createZip(
                dir,
                mapOf(
                    "readme.txt" to "ignore",
                    "subs/movie.srt" to "hello subtitle",
                    "subs/movie.ass" to "later",
                ),
            )
            val extracted = api.extractFirstSubtitle(zip, dir)
            assertEquals("movie.srt", extracted?.name)
            assertEquals("hello subtitle", extracted?.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `extractFirstSubtitle rejects oversized subtitle and removes partial file`() {
        val dir = Files.createTempDirectory("assrt-test").toFile()
        try {
            val zip = createZip(dir, mapOf("big.srt" to "a".repeat(2048)))
            assertThrows(BodyTooLargeException::class.java) {
                runBlocking { api.extractFirstSubtitle(zip, dir, maxBytes = 1024) }
            }
            assertFalse(File(dir, "big.srt").exists())
            assertTrue(dir.listFiles().orEmpty().none { it.name.startsWith(".assrt-extract-") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `copyStreamCapped copies within limit and rejects over limit`() {
        val output = ByteArrayOutputStream()
        val copied = runBlocking {
            api.copyStreamCapped(
                ByteArrayInputStream("hello".toByteArray()),
                output,
                limitBytes = 1024,
            )
        }
        assertEquals(5L, copied)
        assertEquals("hello", output.toString(Charsets.UTF_8.name()))

        assertThrows(BodyTooLargeException::class.java) {
            runBlocking {
                api.copyStreamCapped(
                    ByteArrayInputStream(ByteArray(2048)),
                    ByteArrayOutputStream(),
                    limitBytes = 1024,
                )
            }
        }
    }

    private fun createZip(dir: File, entries: Map<String, String>): File {
        val zipFile = File(dir, "subs.zip")
        ZipOutputStream(zipFile.outputStream().buffered()).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        return zipFile
    }
}
