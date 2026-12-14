package com.oriontv.data.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException

/**
 * MoonTvApi 重试 / 401 上限 / 键格式 / 逐条容错测试（第 4 轮 P0-2/P1-1/P1-8/P2-10/P2-11）。
 * 用拦截器假客户端，不走真网；退避注入 0，不真睡。
 */
class MoonTvApiTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true; coerceInputValues = true }

    private fun responseFor(request: Request, code: Int, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("test")
            .body(body.toResponseBody("application/json".toMediaTypeOrNull()))
            .build()

    private fun api(client: OkHttpClient): MoonTvApi =
        MoonTvApi(client, json, Dispatchers.Unconfined, retryBackoffMs = 0L)

    private fun countingClient(handler: (Request) -> Response): Triple<OkHttpClient, AtomicInteger, AtomicReference<String>> {
        val calls = AtomicInteger(0)
        val lastUrl = AtomicReference("")
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            lastUrl.set(chain.request().url.toString())
            handler(chain.request())
        }.build()
        return Triple(client, calls, lastUrl)
    }

    @Test
    fun `generateKey escapes segments and keeps separator`() {
        assertEquals("agg+123", MoonTvApi.generateKey("agg", "123"))
        assertEquals("a%25b+c%2Bd", MoonTvApi.generateKey("a%b", "c+d"))
        assertEquals("a%2Bb+c%25d", MoonTvApi.generateKey("a+b", "c%d"))
        assertEquals("agg+", MoonTvApi.generateKey("agg", ""))
    }

    @Test
    fun `4xx is not retried and throws IOException`() {
        val (client, calls, _) = countingClient { request -> responseFor(request, 404, "") }
        val thrown = assertThrows(IOException::class.java) {
            runBlocking { api(client).getFavorites("https://example.com") }
        }
        assertTrue(thrown.message!!.contains("404"))
        assertEquals(1, calls.get())
    }

    @Test
    fun `5xx is retried three times then throws`() {
        val (client, calls, _) = countingClient { request -> responseFor(request, 500, "") }
        assertThrows(IOException::class.java) {
            runBlocking { api(client).getServerConfig("https://example.com") }
        }
        assertEquals(4, calls.get())
    }

    @Test
    fun `401 refresh is attempted at most once per call`() {
        val (client, calls, _) = countingClient { request -> responseFor(request, 401, "") }
        val moonTvApi = api(client)
        var refreshCount = 0
        moonTvApi.onUnauthorized = {
            refreshCount++
            true
        }
        assertThrows(UnauthorizedException::class.java) {
            runBlocking { moonTvApi.getServerConfig("https://example.com") }
        }
        // 第 1 次 401 续期后重试 1 次，第 2 次 401 直接抛，不再续期。
        assertEquals(2, calls.get())
        assertEquals(1, refreshCount)
    }

    @Test
    fun `searchVideo returns empty for blank query without network`() {
        val (client, calls, _) = countingClient { _ ->
            throw AssertionError("must not send a request for a blank query")
        }
        val result = runBlocking { api(client).searchVideo("https://example.com", "   ", "r1") }
        assertEquals(emptyList<SearchResult>(), result)
        assertEquals(0, calls.get())
    }

    @Test
    fun `getResources keeps parseable sites when one entry is bad`() {
        val body = """[{"key":"a","api":"http://a","name":"A"},"bad-item",
            {"key":"b","api":"http://b","name":"B"}]"""
        val (client, _, _) = countingClient { request -> responseFor(request, 200, body) }
        val sites = runBlocking { api(client).getResources("https://example.com") }
        assertEquals(listOf("a", "b"), sites.map { it.key })
    }

    @Test
    fun `getFavorites keeps parseable entries when one entry is bad`() {
        val body = """{"agg+1": {"cover":"","title":"好片","source_name":"源","total_episodes":10,"search_title":"好片"},
            "bad": "not-an-object",
            "agg+2": {"cover":"","title":"好片2","source_name":"源","total_episodes":5,"search_title":"好片2"}}"""
        val (client, _, _) = countingClient { request -> responseFor(request, 200, body) }
        val favs = runBlocking { api(client).getFavorites("https://example.com") }
        assertEquals(2, favs.size)
        assertEquals("好片", favs["agg+1"]?.title)
        assertEquals("好片2", favs["agg+2"]?.title)
    }

    @Test
    fun `getFavorites falls back to a single favorite object`() {
        val body = """{"cover":"","title":"单片","source_name":"源","total_episodes":3,"search_title":"单片"}"""
        val (client, _, _) = countingClient { request -> responseFor(request, 200, body) }
        val favs = runBlocking { api(client).getFavorites("https://example.com") }
        assertEquals(1, favs.size)
        assertEquals("单片", favs.values.first().title)
    }

    @Test
    fun `login returns WrongCredentials when response body is not parseable`() {
        val (client, _, _) = countingClient { request -> responseFor(request, 200, "not-json") }
        val result = runBlocking { api(client).login("https://example.com", "u", "p") }
        assertEquals(MoonTvApi.LoginResult.WrongCredentials, result)
    }

    @Test
    fun `login returns WrongCredentials on 401 without retry`() {
        val (client, calls, _) = countingClient { request -> responseFor(request, 401, "") }
        val result = runBlocking { api(client).login("https://example.com", "u", "p") }
        assertEquals(MoonTvApi.LoginResult.WrongCredentials, result)
        assertEquals(1, calls.get())
    }

    @Test
    fun `login does not retry when response body exceeds limit`() {
        // B10-P2-2：响应体超限是确定性失败——重发只会再下载一遍同样的超大体；
        // ResponseTooLargeException 是 IOException 子类，不先拦会被当可重试
        // 网络错再跑一次（execute() 内已有同款专用 catch，login 漏了）
        val bigBody = "x".repeat(2 * 1024 * 1024 + 1)
        val (client, calls, _) = countingClient { request -> responseFor(request, 200, bigBody) }
        val result = runBlocking { api(client).login("https://example.com", "u", "p") }
        assertTrue(result is MoonTvApi.LoginResult.Transient)
        assertEquals(1, calls.get())
    }

    @Test
    fun `login retries once on 5xx and succeeds`() {
        val callCount = AtomicInteger(0)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val n = callCount.incrementAndGet()
            val request = chain.request()
            if (n == 1) responseFor(request, 500, "") else responseFor(request, 200, """{"ok":true}""")
        }.build()
        val result = runBlocking { api(client).login("https://example.com", "u", "p") }
        assertEquals(MoonTvApi.LoginResult.Success, result)
        assertEquals(2, callCount.get())
    }

    @Test
    fun `login returns Transient after two 5xx`() {
        val (client, calls, _) = countingClient { request -> responseFor(request, 500, "") }
        val result = runBlocking { api(client).login("https://example.com", "u", "p") }
        assertTrue(result is MoonTvApi.LoginResult.Transient)
        assertEquals(2, calls.get())
    }

    @Test
    fun `recordKey falls back to normalized title when id is blank`() {
        // 空 id 不再共用 `source+` 空键；标题归一化去空白小写并去掉 +/%。
        assertEquals("agg+title:abc", MoonTvApi.recordKey("agg", "", "A B C"))
        assertEquals("agg+title:ab", MoonTvApi.recordKey("agg", "", "a+b"))
        assertEquals("agg+title:ab", MoonTvApi.recordKey("agg", "", "a%b"))
        assertEquals("agg+title:unknown", MoonTvApi.recordKey("agg", "", "   "))
        // 有 id 时与原来一致。
        assertEquals("agg+123", MoonTvApi.recordKey("agg", "123", "片名"))
    }

    @Test
    fun `recordKey round-trips through split and rejoin`() {
        // FavoritesScreen/HomeModels 按第一个 + 拆键再重拼，键必须不变。
        val key = MoonTvApi.recordKey("agg", "", "好片 + 100%")
        val source = key.substringBefore("+", "")
        val id = key.substringAfter("+", "")
        assertEquals("agg", source)
        assertEquals(key, MoonTvApi.recordKey(source, id, "好片 + 100%"))
    }

    @Test
    fun `getFavorites throws on json array body instead of silently returning empty`() {
        // B8-P2-8：数组体不再静默返回空表——调用方会拿空表覆盖 lastGood* 并清
        // loadFailed，等于悄悄清空用户收藏；现在抛错，让调用方保留旧表 + 置失败标记。
        val body = """[{"cover":"","title":"单片","source_name":"源","total_episodes":3,"search_title":"单片"}]"""
        val (client, _, _) = countingClient { request -> responseFor(request, 200, body) }
        assertThrows(IOException::class.java) {
            runBlocking { api(client).getFavorites("https://example.com") }
        }
    }

    @Test
    fun `getFavorites derives key from source and title when single object has no key`() {
        // B8-P2-12：整表拉取（key==null）时服务端回单条对象，旧实现用 "" 作键
        // 混进收藏表；现在按影片自身的来源 + 标题派生 recordKey。
        val body = """{"cover":"","title":"单片","source_name":"源","total_episodes":3,"search_title":"单片"}"""
        val (client, _, _) = countingClient { request -> responseFor(request, 200, body) }
        val favs = runBlocking { api(client).getFavorites("https://example.com") }
        assertEquals(1, favs.size)
        assertEquals("源+title:单片", favs.keys.first())
        assertEquals("单片", favs.values.first().title)
    }

    @Test
    fun `getFavorites throws on unexpected object shape`() {
        // B8-P2-8：对象体无收藏字段也不再静默空表。
        val (client, _, _) = countingClient { request -> responseFor(request, 200, """{"foo":1}""") }
        assertThrows(IOException::class.java) {
            runBlocking { api(client).getFavorites("https://example.com") }
        }
    }

    @Test
    fun `getSearchHistory throws on undecodable body instead of silently returning empty`() {
        // B8-P2-8/B8-P2-11：解码失败不再静默返回空列表、无日志。
        val (client, _, _) = countingClient { request -> responseFor(request, 200, """{"not":"a-list"}""") }
        assertThrows(IOException::class.java) {
            runBlocking { api(client).getSearchHistory("https://example.com") }
        }
    }

    @Test
    fun `getPlayRecords throws on non-object body instead of silently returning empty`() {
        // B8-P2-8：非对象体不再静默返回空表。
        val (client, _, _) = countingClient { request -> responseFor(request, 200, """[{"title":"x"}]""") }
        assertThrows(IOException::class.java) {
            runBlocking { api(client).getPlayRecords("https://example.com") }
        }
    }

    @Test
    fun `getDoubanData encodes type parameter`() {
        val (client, _, lastUrl) = countingClient { request ->
            responseFor(request, 200, """{"code":200,"list":[]}""")
        }
        runBlocking { api(client).getDoubanData("https://example.com", "电影", "动作") }
        assertTrue(lastUrl.get().contains("type=%E7%94%B5%E5%BD%B1"))
        assertFalse(lastUrl.get().contains("type=电影"))
    }

    @Test
    fun `getDoubanData rejects non-200 code`() {
        // B14-P2-4：成功 code 恒为 200（服务端 /api/douban 约定，见
        // getDoubanData 注释）；非 200 即抛错走占位行，不当“没内容”静默丢行。
        val (client, _, _) = countingClient { request ->
            responseFor(request, 200, """{"code":500,"message":"豆瓣侧失败","list":[]}""")
        }
        assertThrows(IOException::class.java) {
            runBlocking { api(client).getDoubanData("https://example.com", "电影", "热门") }
        }
    }

    @Test
    fun `getDoubanData falls back to asia base when primary fails`() {
        // 第 93 轮：主服务器豆瓣失败回落亚洲站备用地址（仅元数据腿）。
        val seenHosts = mutableListOf<String>()
        val (client, _, _) = countingClient { request ->
            seenHosts += request.url.host
            if (request.url.host == "moontv-asia.pages.dev") {
                responseFor(request, 200, """{"code":200,"list":[{"id":"1","title":"片"}]}""")
            } else {
                responseFor(request, 404, "")
            }
        }
        val result = runBlocking {
            api(client).getDoubanData("https://movie.example.com", "tv", "热门")
        }
        assertEquals(1, result.list.orEmpty().size)
        assertEquals(listOf("movie.example.com", "moontv-asia.pages.dev"), seenHosts)
    }

    @Test
    fun `getDoubanData blank base does not fall back`() {
        // 第 93 轮：未配置（空地址）保持原语义，不偷偷切备用地址。
        val (client, calls, _) = countingClient { request ->
            responseFor(request, 200, """{"code":200,"list":[]}""")
        }
        assertThrows(Exception::class.java) {
            runBlocking { api(client).getDoubanData("", "tv", "热门") }
        }
        assertEquals(0, calls.get())
    }

    // 第 3 轮收尾 B-P2-8：服务端写操作解码失败默认 false，不再当成功。
    @Test
    fun `addFavorite decode failure defaults to false`() {
        val (client, calls, _) = countingClient { request -> responseFor(request, 200, "not-json{{{") }
        val ok = runBlocking { api(client).addFavorite("https://example.com", "k", Favorite()) }
        assertFalse(ok)
        assertEquals(1, calls.get())
    }

    @Test
    fun `deleteFavorite decode failure defaults to false`() {
        val (client, calls, _) = countingClient { request -> responseFor(request, 200, "not-json{{{") }
        val ok = runBlocking { api(client).deleteFavorite("https://example.com", "k") }
        assertFalse(ok)
        assertEquals(1, calls.get())
    }

    @Test
    fun `savePlayRecord decode failure defaults to false`() {
        val (client, calls, _) = countingClient { request -> responseFor(request, 200, "not-json{{{") }
        val ok = runBlocking {
            api(client).savePlayRecord("https://example.com", "k", PlayRecord())
        }
        assertFalse(ok)
        assertEquals(1, calls.get())
    }

    // 第 3 轮收尾 B-P2-9：搜索 JSON 损坏时抛错，与“无结果”区分。
    @Test
    fun `searchVideos corrupt JSON throws instead of empty list`() {
        val (client, _, _) = countingClient { request -> responseFor(request, 200, "not-json{{{") }
        assertThrows(IOException::class.java) {
            runBlocking { api(client).searchVideos("https://example.com", "庆余年") }
        }
    }

    @Test
    fun `searchVideos results field not an array throws`() {
        val (client, _, _) = countingClient { request ->
            responseFor(request, 200, """{"results": "oops"}""")
        }
        assertThrows(IOException::class.java) {
            runBlocking { api(client).searchVideos("https://example.com", "庆余年") }
        }
    }

    @Test
    fun `searchVideos missing results field is empty list`() {
        val (client, _, _) = countingClient { request -> responseFor(request, 200, """{"foo": 1}""") }
        val results = runBlocking { api(client).searchVideos("https://example.com", "庆余年") }
        assertTrue(results.isEmpty())
    }

    // 第 3 轮收尾 B-P2-13：去掉外层重试后，一次超时最多发 4 次（execute 内重试 3 次）。
    @Test
    fun `getResources timeout is retried only inside execute`() {
        val (client, calls, _) = countingClient { _ -> throw SocketTimeoutException("timed out") }
        assertThrows(IOException::class.java) {
            runBlocking { api(client).getResources("https://example.com") }
        }
        assertEquals(4, calls.get())
    }

    @Test
    fun `logout rethrows CancellationException`() {
        // D6-P2-7：登出中途被取消时，取消必须原样抛出，不能被 runCatching 吞掉。
        val (client, _, _) = countingClient { _ -> throw CancellationException("cancelled") }
        assertThrows(CancellationException::class.java) {
            runBlocking { api(client).logout("https://example.com") }
        }
    }

    @Test
    fun `logout swallows network errors`() {
        // D6-P2-7 的另一半：登出仍是 best-effort，网络错照常吞掉、不阻断收尾。
        val (client, _, _) = countingClient { _ -> throw IOException("server down") }
        runBlocking { api(client).logout("https://example.com") }
    }

    @Test
    fun `401 refresh success retries POST once`() {
        // D6-P2-8：401 是鉴权前置拒绝、请求未被执行，续期成功后 POST 也重发一次，
        // 不再报“登录已过期”让用户手动重试。
        var seen = 0
        val (client, calls, _) = countingClient { request ->
            if (seen++ == 0) responseFor(request, 401, "") else {
                responseFor(request, 200, """{"success": true}""")
            }
        }
        val moonTvApi = api(client)
        moonTvApi.onUnauthorized = { true }
        val ok = runBlocking {
            moonTvApi.addFavorite("https://example.com", "k", Favorite(title = "片"))
        }
        assertTrue(ok)
        assertEquals(2, calls.get())
    }

    @Test
    fun `401 refresh failure still throws for POST`() {
        // D6-P2-8 的另一半：续期失败时 POST 照常抛 UnauthorizedException，不盲重试。
        val (client, calls, _) = countingClient { request -> responseFor(request, 401, "") }
        val moonTvApi = api(client)
        moonTvApi.onUnauthorized = { false }
        assertThrows(UnauthorizedException::class.java) {
            runBlocking {
                moonTvApi.addFavorite("https://example.com", "k", Favorite(title = "片"))
            }
        }
        assertEquals(1, calls.get())
    }

    @Test
    fun `getPlayRecords with key sends keyed url`() {
        // D7-P2-7：查一条记录发 ?key= 单条查询，不再全表拉取；服务端忽略
        // 参数回整表时，客户端按 key 取值结果仍正确。
        val body = """{"agg+1": {"title":"片一","source_name":"源","cover":"","index":1,"total_episodes":10,"play_time":5,"total_time":100,"save_time":123},
            "agg+2": {"title":"片二","source_name":"源","cover":"","index":2,"total_episodes":12,"play_time":6,"total_time":120,"save_time":124}}"""
        val (client, _, lastUrl) = countingClient { request -> responseFor(request, 200, body) }
        val records = runBlocking { api(client).getPlayRecords("https://example.com", "agg+1") }
        assertTrue(lastUrl.get().contains("api/playrecords?key=agg%2B1"))
        assertEquals(2, records.size)
        assertEquals("片一", records.getValue("agg+1").title)
    }

    @Test
    fun `getPlayRecords with key wraps single object response`() {
        // D7-P2-7：服务端直接回单条 PlayRecord 对象时（与 getFavorites 单条
        // 兜底同款），按 key 包成单条表，不丢记录。
        val body = """{"title":"片一","source_name":"源","cover":"","index":1,"total_episodes":10,"play_time":5,"total_time":100,"save_time":123}"""
        val (client, _, _) = countingClient { request -> responseFor(request, 200, body) }
        val records = runBlocking { api(client).getPlayRecords("https://example.com", "agg+1") }
        assertEquals(1, records.size)
        assertEquals("片一", records.getValue("agg+1").title)
    }

    @Test
    fun `getPlayRecords without key keeps full table url`() {
        // D7-P2-7 的另一半：整表查询（getAllWithKeys 用）不带 ?key=，行为不变。
        val body = """{"agg+1": {"title":"片一","source_name":"源","cover":"","index":1,"total_episodes":10,"play_time":5,"total_time":100,"save_time":123}}"""
        val (client, _, lastUrl) = countingClient { request -> responseFor(request, 200, body) }
        val records = runBlocking { api(client).getPlayRecords("https://example.com") }
        assertFalse(lastUrl.get().contains("?key="))
        assertEquals(1, records.size)
    }

    @Test
    fun `getFavorites with key returns empty map for JSON null body`() {
        // D8-P1-1：服务端“未收藏”合法回 JSON null（Favorite | null），
        // 不是错误——按空表处理，不得抛错；否则 favoriteState() 误判 UNKNOWN、
        // toggle() 的 existsCheck 抛错，服务端模式下收藏加不上。
        val (client, _, _) = countingClient { request -> responseFor(request, 200, "null") }
        val favs = runBlocking { api(client).getFavorites("https://example.com", "agg+1") }
        assertTrue(favs.isEmpty())
    }

    @Test
    fun `getFavorites with key returns empty map for whitespace-padded null body`() {
        // D8-P1-1 的另一半：体带空白/换行的 null 同样按空表处理。
        val (client, _, _) = countingClient { request -> responseFor(request, 200, "  null\n") }
        val favs = runBlocking { api(client).getFavorites("https://example.com", "agg+1") }
        assertTrue(favs.isEmpty())
    }

    @Test
    fun `getFavorites without key still throws on JSON null body`() {
        // D8-P1-1 的边界：整表查询服务端恒回对象表（空为 {}），null 体是
        // 非预期 shape，仍按 B8-P2-8 抛错保留旧表，不静默清空。
        val (client, _, _) = countingClient { request -> responseFor(request, 200, "null") }
        assertThrows(IOException::class.java) {
            runBlocking { api(client).getFavorites("https://example.com") }
        }
    }

    @Test
    fun `getPlayRecords converts server 1-based index to local 0-based`() {
        // D8-P1-2 读侧：服务端 index 是 1 基（第 1 集 = 1），本地模型是
        // 0 基——返回的记录统一减 1，否则服务端断点续播全集对不上。
        val body = """{"agg+1": {"title":"片一","source_name":"源","cover":"","index":1,"total_episodes":10,"play_time":5,"total_time":100,"save_time":123},
            "agg+2": {"title":"片二","source_name":"源","cover":"","index":2,"total_episodes":12,"play_time":6,"total_time":120,"save_time":124}}"""
        val (client, _, _) = countingClient { request -> responseFor(request, 200, body) }
        val records = runBlocking { api(client).getPlayRecords("https://example.com") }
        assertEquals(0, records.getValue("agg+1").index)
        assertEquals(1, records.getValue("agg+2").index)
    }

    @Test
    fun `getPlayRecords clamps dirty zero index to zero`() {
        // D8-P1-2 读侧兜底：服务端脏记录 index=0（网页端亦有）减 1 不得
        // 变成 -1，钳到 0。
        val body = """{"agg+1": {"title":"片一","source_name":"源","cover":"","index":0,"total_episodes":10,"play_time":5,"total_time":100,"save_time":123}}"""
        val (client, _, _) = countingClient { request -> responseFor(request, 200, body) }
        val records = runBlocking { api(client).getPlayRecords("https://example.com") }
        assertEquals(0, records.getValue("agg+1").index)
    }

    @Test
    fun `savePlayRecord posts 1-based index`() {
        // D8-P1-2 写侧：本地第 1 集（index=0）发给服务端时必须是 1，
        // 否则 POST 校验 index < 1 即 400、断点永远存不上。
        val postedBody = AtomicReference("")
        val (client, _, _) = countingClient { request ->
            request.body?.let { body -> postedBody.set(Buffer().also { body.writeTo(it) }.readUtf8()) }
            responseFor(request, 200, """{"success": true}""")
        }
        val ok = runBlocking {
            api(client).savePlayRecord(
                "https://example.com",
                "agg+1",
                PlayRecord(title = "片一", source_name = "源", index = 0, total_episodes = 10, play_time = 5, total_time = 100, save_time = 123),
            )
        }
        assertTrue(ok)
        assertTrue(postedBody.get().contains("\"index\":1"))
    }

    @Test
    fun `record index conversion is inverse with clamping`() {
        // D8-P1-2 纯逻辑：写 +1 / 读 -1 互逆；脏值钳制（写侧 ≥1、读侧 ≥0）。
        assertEquals(1, MoonTvApi.toServerRecordIndex(0))
        assertEquals(2, MoonTvApi.toServerRecordIndex(1))
        assertEquals(0, MoonTvApi.toLocalRecordIndex(1))
        assertEquals(1, MoonTvApi.toLocalRecordIndex(2))
        assertEquals(0, MoonTvApi.toLocalRecordIndex(0))
        assertEquals(0, MoonTvApi.toLocalRecordIndex(-3))
        assertEquals(1, MoonTvApi.toServerRecordIndex(-5))
    }

    @Test
    fun `getPlayRecords without key wraps single object with derived key`() {
        // D8-P2-5：与 getFavorites 统一口径——整表查询遇单对象时按派生键
        // 包成单条表（不经 lenient 解码得空表丢记录）；index 同时按 1 基换算。
        val body = """{"title":"片一","source_name":"源","cover":"","index":3,"total_episodes":10,"play_time":5,"total_time":100,"save_time":123}"""
        val (client, _, _) = countingClient { request -> responseFor(request, 200, body) }
        val records = runBlocking { api(client).getPlayRecords("https://example.com") }
        assertEquals(1, records.size)
        assertEquals("源+title:片一", records.keys.single())
        assertEquals(2, records.values.single().index)
    }
}
