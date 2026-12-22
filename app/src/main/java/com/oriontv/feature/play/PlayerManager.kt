package com.oriontv.feature.play

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.oriontv.core.util.AppLog
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.SSLException

/**
 * 播放器代际/所有者 token（纯逻辑，可单测；见 PlaybackGenerationTest）：
 * 直播与点播两个 ViewModel 共用一个 PlayerManager 单例，各自 onCleared 都
 * 会异步 pause/stop；没有代际校验时，后销毁的 VM 会停掉先启动的另一页的播放。
 * 每次认领播放 +1 代，清理时只停自己那一代。
 */
class PlaybackGeneration {
    private var generation: Long = 0L

    /** 认领播放，返回本代 token。 */
    fun claim(): Long = ++generation

    /** 该 token 是否仍是当前代（即认领者仍是最新所有者）。0 号 token 从未发放过，永远不算当前代。 */
    fun isCurrent(token: Long): Boolean = token != 0L && token == generation
}

/**
 * 第 92 轮：流请求头注册表（纯逻辑，可单测）——M3U 里 `#EXTVLCOPT` / 管道
 * 后缀带的 User-Agent / Referer 按**源站 origin**（scheme://host[:port]）
 * 登记：HLS 分片地址与播放列表地址不同、但同源站，按整条 URL 登记分片请求
 * 就匹配不上、头只打在 manifest 上照样被 CDN 拦。同源站多台不同头时后登记
 * 的覆盖先登记的（真实源同源站头一致，无影响）。条数封顶防无限涨。
 */
class StreamHeaderRegistry(private val maxEntries: Int = MAX_ENTRIES) {
    // 第 104 轮：改真 LRU（accessOrder）——旧实现是 FIFO 队列，重登记已有
    // 源站、或分片请求命中都不刷新顺序，正在播的台只要登记得早，之后凑满
    // 64 个源站就被淘汰，请求头丢失被 CDN 拦。全部读写都在 @Synchronized
    // 方法内，不再需要 ConcurrentHashMap（与 InMemoryCookieJar 同款）。
    private val byOrigin = object : LinkedHashMap<String, Map<String, String>>(
        16, 0.75f, true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, Map<String, String>>?,
        ): Boolean = size > maxEntries
    }

    /** 登记 [url] 所在源站的请求头；头为空 = 清掉该源站的登记。 */
    @Synchronized
    fun register(url: String, headers: Map<String, String>) {
        val origin = originKey(url) ?: return
        if (headers.isEmpty()) {
            byOrigin.remove(origin)
            return
        }
        // accessOrder 下 put 已有键也算访问，自动刷新到最新。
        byOrigin[origin] = headers
    }

    /** [requestUrl]（manifest / 分片 / 字幕等实际请求地址）应带的请求头。 */
    @Synchronized
    fun headersFor(requestUrl: String): Map<String, String> {
        val origin = originKey(requestUrl) ?: return emptyMap()
        // get 命中算访问：长播的台不被后来登记的源站挤掉。
        return byOrigin[origin].orEmpty()
    }

    companion object {
        const val MAX_ENTRIES = 64

        /**
         * 取 URL 的 origin 键（scheme 与 host 小写、非默认显式端口保留）；
         * 不是 http(s) 或解析不出 host 时返回 null。纯函数，可单测。
         * 第 104 轮：默认端口（http:80/https:443）与 host 尾点归一掉——
         * 播放列表带显式默认端口、分片不带（或反过来）时是同一源站，
         * 旧实现键不同导致分片匹配不上请求头。
         */
        fun originKey(url: String): String? {
            val schemeEnd = url.indexOf("://")
            if (schemeEnd <= 0) return null
            val scheme = url.substring(0, schemeEnd).lowercase()
            if (scheme != "http" && scheme != "https") return null
            val rest = url.substring(schemeEnd + 3)
            val authority = rest.takeWhile { it != '/' && it != '?' && it != '#' }
                .substringAfterLast('@')
                .lowercase()
            if (authority.isEmpty()) return null
            // 拆 host 与端口（IPv6 字面量带方括号，端口在 ] 之后）。
            val host: String
            val port: String?
            if (authority.startsWith("[")) {
                val close = authority.indexOf(']')
                if (close < 0) return null
                host = authority.substring(0, close + 1)
                val tail = authority.substring(close + 1)
                port = if (tail.startsWith(":")) tail.substring(1) else null
                if (tail.isNotEmpty() && port == null) return null
            } else {
                val colon = authority.lastIndexOf(':')
                if (colon >= 0) {
                    host = authority.substring(0, colon)
                    port = authority.substring(colon + 1)
                } else {
                    host = authority
                    port = null
                }
            }
            if (host.isEmpty()) return null
            if (port != null && (port.isEmpty() || port.any { !it.isDigit() })) return null
            val normalizedHost = host.removeSuffix(".")
            if (normalizedHost.isEmpty()) return null
            val defaultPort = if (scheme == "http") "80" else "443"
            return if (port == null || port == defaultPort) {
                "$scheme://$normalizedHost"
            } else {
                "$scheme://$normalizedHost:$port"
            }
        }
    }
}

/**
 * 第 92 轮：给 HTTP 请求注入注册表里的请求头（见 [StreamHeaderRegistry]）。
 * 每次 open 前按请求地址查头并 setRequestProperty；无登记的源站行为与
 * 默认数据源完全一致（点播不受影响）。
 */
@SuppressLint("UnsafeOptInUsageError") // media3 数据源 API 标了 UnstableApi，注入头只能走这里
private class HeaderInjectingHttpDataSourceFactory(
    private val registry: StreamHeaderRegistry,
) : HttpDataSource.Factory {
    // 第 100 轮：连接/读超时由默认 8 秒放宽到 15 秒（见
    // ResilientLoadErrorHandlingPolicy 类注释：清单经 Worker 转发、
    // 家里网络慢，8 秒读超时会把慢响应误判成断流）。
    private val delegateFactory = DefaultHttpDataSource.Factory()
        .setConnectTimeoutMs(ResilientLoadErrorHandlingPolicy.HTTP_CONNECT_TIMEOUT_MS)
        .setReadTimeoutMs(ResilientLoadErrorHandlingPolicy.HTTP_READ_TIMEOUT_MS)

    override fun createDataSource(): HttpDataSource {
        val delegate = delegateFactory.createDataSource()
        return object : HttpDataSource by delegate {
            override fun open(dataSpec: DataSpec): Long {
                for ((name, value) in registry.headersFor(dataSpec.uri.toString())) {
                    delegate.setRequestProperty(name, value)
                }
                return delegate.open(dataSpec)
            }
        }
    }

    override fun setDefaultRequestProperties(
        defaultRequestProperties: Map<String, String>,
    ): HttpDataSource.Factory {
        delegateFactory.setDefaultRequestProperties(defaultRequestProperties)
        return this
    }
}

/**
 * 第 100 轮：加载错误重试策略（纯逻辑部分可单测）——Media3 默认只重试
 * 3 次、退避 0/1/2 秒就把错误抛给上层。直播清单经自家 Worker 转发、
 * 家里网络到 CDN 又慢，清单刷新一抖（慢响应/503/票据轮换那一下 403）
 * 3 次很快烧完，缓冲（央视清单窗口只有约 18 秒）耗尽后就断流，表现为
 * “播约 40 多秒自动断”（播出+缓冲耗尽+30 秒看门狗）。清单/分片/渐进
 * 直播改重试 6 次、退避 1/2/3/5/8 秒（窗口约 19 秒），扛过上游毛刺；
 * 不可重试的错误（解析失败、文件不存在、明文被拦等）仍按默认立即抛，
 * 点播死源不被拖慢（另有 20 秒就绪超时兜底换源）。
 */
@SuppressLint("UnsafeOptInUsageError") // LoadErrorHandlingPolicy 是 media3 UnstableApi
class ResilientLoadErrorHandlingPolicy : DefaultLoadErrorHandlingPolicy() {

    override fun getMinimumLoadableRetryCount(dataType: Int): Int =
        minimumRetryCount(dataType)

    override fun getRetryDelayMsFor(
        loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo,
    ): Long {
        val defaultDelay = super.getRetryDelayMsFor(loadErrorInfo)
        if (defaultDelay == C.TIME_UNSET) return C.TIME_UNSET
        return retryDelayMs(loadErrorInfo.errorCount)
    }

    companion object {
        /** 清单/分片/渐进直播的最小重试次数（默认 3 次太少，见类注释）。 */
        const val LIVE_MIN_RETRY_COUNT = 6

        /** 其他数据类型沿用 Media3 默认重试次数。 */
        const val DEFAULT_MIN_RETRY_COUNT = 3

        /** HTTP 连接超时（毫秒）：默认 8 秒，家里网络到 CDN 慢时不够。 */
        const val HTTP_CONNECT_TIMEOUT_MS = 15_000

        /** HTTP 读超时（毫秒）：默认 8 秒；清单经 Worker 转发实测可达数秒。 */
        const val HTTP_READ_TIMEOUT_MS = 15_000

        /** 开播前要攒的缓冲（毫秒）：直播实时到达，2 秒够起播。 */
        const val BUFFER_FOR_PLAYBACK_MS = 2_000

        /** 重缓冲后要攒的缓冲（毫秒）：默认 5 秒，实时流攒满等于多冻几秒。 */
        const val BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 3_000

        /** 按数据类型取最小重试次数（纯函数，可单测）。 */
        fun minimumRetryCount(dataType: Int): Int = when (dataType) {
            C.DATA_TYPE_MANIFEST,
            C.DATA_TYPE_MEDIA,
            C.DATA_TYPE_MEDIA_PROGRESSIVE_LIVE -> LIVE_MIN_RETRY_COUNT
            else -> DEFAULT_MIN_RETRY_COUNT
        }

        /**
         * 第几次失败后等多久再重试（纯函数，可单测）：1/2/3/5/8 秒递增、
         * 封顶 8 秒；errorCount 从 1 起（Media3 语义），小于 1 按第 1 次算。
         */
        fun retryDelayMs(errorCount: Int): Long = when {
            errorCount <= 1 -> 1_000L
            errorCount == 2 -> 2_000L
            errorCount == 3 -> 3_000L
            errorCount == 4 -> 5_000L
            else -> 8_000L
        }
    }
}

/**
 * ExoPlayer 单例（plan §4.5）：点播与直播共用，换 MediaItem 即换台/换集；
 * Player.Listener 翻译成沿用 PlaybackStatus 形状
 *（isLoaded/isPlaying/isBuffering/positionMs/durationMs/didJustFinish/error），
 * 降低各页改造成本。
 *
 * 超时与错误：VOD 就绪 20 秒超时；直播 15 秒超时；错误分结构化类型（SSL/网络/其他），
 * 不再用 RN 的错误字符串包含判断。自动换源策略照搬 plan §4.5。
 */
@Singleton
class PlayerManager @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    /** 应用上下文（供调用方取缓存目录等；第 76 轮 v2.0.15：在线字幕下载落盘用）。 */
    val appContext: Context get() = context

    /** 第 92 轮：直播流请求头注册表（M3U EXTVLCOPT / 管道后缀，见类注释）。 */
    private val streamHeaders = StreamHeaderRegistry()

    /**
     * 登记某条流地址所在源站的请求头（直播开播/预加载前调；头为空清登记）。
     * 必须在挂媒体项之前调，manifest 首请求才带得上头。
     */
    fun setStreamHeaders(url: String, headers: Map<String, String>) {
        streamHeaders.register(url, headers)
    }

    val player: ExoPlayer by lazy { buildPlayer() }

    @SuppressLint("UnsafeOptInUsageError") // DefaultMediaSourceFactory 是 media3 UnstableApi
    private fun buildPlayer(): ExoPlayer {
        // 第 92 轮：HTTP 数据源换成带请求头注入的（其余 file/content 等
        // 仍走 DefaultDataSource 分发，行为不变）。
        val dataSourceFactory = DefaultDataSource.Factory(
            context,
            HeaderInjectingHttpDataSourceFactory(streamHeaders),
        )
        return ExoPlayer.Builder(context)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(dataSourceFactory)
                    // 第 100 轮：清单/分片重试加码，扛上游毛刺不断流。
                    .setLoadErrorHandlingPolicy(ResilientLoadErrorHandlingPolicy()),
            )
            .setLoadControl(
                // 第 100 轮：min/max 缓冲沿用默认 50 秒（后台继续攒余量），
                // 只降起播/重缓冲门槛，实时流卡一下能更快续播。
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(
                        DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
                        DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
                        ResilientLoadErrorHandlingPolicy.BUFFER_FOR_PLAYBACK_MS,
                        ResilientLoadErrorHandlingPolicy.BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
                    )
                    .build(),
            )
            .build()
    }

    /** 播放所有权代际：各页 onCleared 只停自己那一代（见 PlaybackGeneration）。 */
    private val ownership = PlaybackGeneration()

    /** 认领播放，返回本代 token（进页时调一次）。 */
    fun claimPlayback(): Long = ownership.claim()

    /** 该 token 是否仍是当前播放所有者（A4-P2-9：错误回调的归属校验用）。 */
    fun isCurrentOwner(token: Long): Boolean = ownership.isCurrent(token)

    /** 只有 token 仍是当前代时才暂停（过期代的清理不碰别人的播放）。 */
    fun pauseIfOwner(token: Long) {
        if (ownership.isCurrent(token)) pause()
    }

    /** 只有 token 仍是当前代时才停播。 */
    fun stopIfOwner(token: Long) {
        if (ownership.isCurrent(token)) stop()
    }

    /** 当前播放状态（沿用 RN PlaybackStatus 形状）。 */
    data class PlaybackStatus(
        val isLoaded: Boolean = false,
        val isPlaying: Boolean = false,
        val isBuffering: Boolean = false,
        val positionMs: Long = 0L,
        val durationMs: Long = 0L,
        val didJustFinish: Boolean = false,
        val error: PlayerError? = null,
    )

    /** 结构化播放错误（替代 RN 的错误字符串匹配）。 */
    sealed interface PlayerError {
        /** SSL/证书错误。 */
        data object Ssl : PlayerError

        /** 网络错误（超时/断网/5xx）。 */
        data object Network : PlayerError

        /** 其他错误。 */
        data class Other(val message: String? = null) : PlayerError
    }

    fun playUrl(url: String, startPositionMs: Long = 0L, autoPlay: Boolean = true) {
        player.setMediaItem(MediaItem.fromUri(url))
        if (startPositionMs > 0) player.seekTo(startPositionMs)
        player.prepare()
        // A19-P2-2：autoPlay=false 时只挂项、不自动播出——暂停态 reclaim
        // 重挂媒体项用（播放器里无媒体项时页面会黑屏）；恢复播出走 togglePlayPause。
        if (autoPlay) player.play()
    }

    /**
     * 外挂字幕开播（第 76 轮 v2.0.15）：把字幕文件作为 SubtitleConfiguration
     * 挂到媒体项上，Media3 渲染外挂字幕（.srt/.vtt/.ass/.ttml 均支持）。
     * subtitleUri 为 null 或 mimeType 为 null 时等同 playUrl（无外挂字幕）。
     * 外挂字幕是“挂在媒体项上”的：换片/重挂必须重新传，PlayViewModel 在
     * startEpisode 里按当前外挂字幕重传；清除外挂字幕后用 playUrl 重挂即去掉。
     */
    fun playUrlWithSubtitle(
        url: String,
        subtitleUri: Uri?,
        subtitleMimeType: String?,
        subtitleLabel: String? = null,
        startPositionMs: Long = 0L,
        autoPlay: Boolean = true,
    ) {
        val mediaItem = if (subtitleUri != null && subtitleMimeType != null) {
            MediaItem.Builder()
                .setUri(url)
                .setSubtitleConfigurations(
                    listOf(
                        MediaItem.SubtitleConfiguration.Builder(subtitleUri)
                            .setMimeType(subtitleMimeType)
                            .setLanguage("zh")
                            .setLabel(subtitleLabel)
                            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                            .build(),
                    ),
                )
                .build()
        } else {
            MediaItem.fromUri(url)
        }
        player.setMediaItem(mediaItem)
        if (startPositionMs > 0) player.seekTo(startPositionMs)
        player.prepare()
        if (autoPlay) player.play()
    }

    /**
     * 直播切台预加载（第 76 轮 v2.0.15）：给正在播的直播项后面挂下一台，
     * 播放器自动预缓冲下一项；切到下一台时 [advanceToPreloaded] 直接切已缓冲
     * 的项，不用重新建链、拉 manifest。只用于直播；点播仍走 playUrl 单项。
     * 刚瞬切完（当前项是第 1 项）时先去掉已播完的旧项、当前项落回第 0 项，
     * 再挂新下一项；已有下一项且就是目标时不动（已在缓冲）。
     * 任何一步异常只记日志、不崩溃（调用方走 playUrl 兜底）。
     */
    fun preloadNext(url: String) {
        try {
            if (player.mediaItemCount == 0) return
            if (player.currentMediaItemIndex == 1) {
                player.removeMediaItem(0)
            }
            if (player.currentMediaItemIndex != 0) return
            val current = player.currentMediaItem?.localConfiguration?.uri?.toString()
            if (current == url) return
            if (player.mediaItemCount >= 2) {
                val next = player.getMediaItemAt(1).localConfiguration?.uri?.toString()
                if (next == url) return
                player.removeMediaItem(1)
            }
            player.addMediaItem(MediaItem.fromUri(url))
        } catch (e: Exception) {
            AppLog.w("PlayerManager", "预加载下一台失败：${e.message}")
        }
    }

    /**
     * 切到已预加载的下一项（第 76 轮 v2.0.15）：目标台就是预加载的下一项时
     * 瞬切（已缓冲），返回 true；否则返回 false，调用方走 playUrl 正常开播。
     * 切完后播放列表是 [旧台, 新台]、当前项第 1 项，下一次 [preloadNext]
     * 会先去掉旧项再挂新下一项。
     */
    fun advanceToPreloaded(targetUrl: String): Boolean {
        return try {
            if (player.mediaItemCount < 2) return false
            if (player.currentMediaItemIndex != 0) return false
            val next = player.getMediaItemAt(1).localConfiguration?.uri?.toString()
            if (next != targetUrl) return false
            player.seekToNextMediaItem()
            player.play()
            true
        } catch (e: Exception) {
            AppLog.w("PlayerManager", "瞬切预加载失败：${e.message}")
            false
        }
    }

    fun play() {
        player.play()
    }

    /**
     * 第 100 轮：落后直播窗口（BEHIND_LIVE_WINDOW）时跳回直播边缘重播
     * 同一条线路——清单窗口滑过去了、当前位置已不在窗口内，seek 到默认
     * 位置（直播边缘）+ prepare 即可恢复，不必换线/跳台。调用方负责
     * 次数封顶（窗口内重试上限），防过期清单死循环。
     */
    fun restartAtLiveEdge() {
        player.seekToDefaultPosition()
        player.prepare()
        player.play()
    }

    fun pause() {
        player.pause()
    }

    fun seekTo(positionMs: Long) {
        player.seekTo(positionMs)
    }

    /** 倍速（按影片记忆，由 PlayViewModel 在开播时恢复）。 */
    fun setPlaybackSpeed(rate: Float) {
        player.playbackParameters = PlaybackParameters(rate)
    }

    /**
     * 当前媒体的内嵌字幕轨（第 70 轮：字幕功能薄桥，只读 currentTracks、不改选择）。
     * TEXT 组逐条展开；label 缺失时留空串，展示名由 [subtitleDisplayName] 按语言派生。
     * 播放器未就绪/无媒体时返回空列表，不抛错（调用方按“无字幕”展示）。
     */
    fun availableSubtitleTracks(): List<SubtitleTrackInfo> = try {
        player.currentTracks.groups.flatMapIndexed { groupIndex, group ->
            if (group.type != C.TRACK_TYPE_TEXT) {
                emptyList()
            } else {
                (0 until group.length).map { trackIndex ->
                    val format = group.getTrackFormat(trackIndex)
                    SubtitleTrackInfo(
                        label = format.label.orEmpty(),
                        language = format.language,
                        groupIndex = groupIndex,
                        trackIndex = trackIndex,
                    )
                }
            }
        }
    } catch (e: Exception) {
        AppLog.w("PlayerManager", "读字幕轨失败：${e.message}")
        emptyList()
    }

    /**
     * 选字幕轨（第 70 轮：字幕功能薄桥）。null = 关字幕（清 override + 禁用 TEXT 型）；
     * 非 null = 下发该组/下标的 override（先解禁 TEXT 型，否则 override 不生效）。
     * group 下标已失效（换片后旧轨）时直接返回，不抛错；其他异常记日志、不崩溃——
     * 状态层仍以旧选择展示，PlayViewModel 下次 onTracksChanged 刷新时再试。
     */
    fun setSubtitleTrack(track: SubtitleTrackInfo?) {
        try {
            val params = player.trackSelectionParameters.buildUpon()
            if (track == null) {
                params.clearOverridesOfType(C.TRACK_TYPE_TEXT)
                params.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            } else {
                val group = player.currentTracks.groups.getOrNull(track.groupIndex)?.mediaTrackGroup
                    ?: return
                params.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                params.setOverrideForType(TrackSelectionOverride(group, track.trackIndex))
            }
            player.trackSelectionParameters = params.build()
        } catch (e: Exception) {
            AppLog.w("PlayerManager", "选字幕轨失败：${e.message}")
        }
    }

    /** 停播（不 release 单例，直播页还共用它）。 */
    fun stop() {
        player.stop()
        player.clearMediaItems()
    }

    val currentPositionMs: Long get() = player.currentPosition.coerceAtLeast(0L)
    val durationMs: Long get() = player.duration.coerceAtLeast(0L)
    val bufferedPositionMs: Long get() = player.bufferedPosition.coerceAtLeast(0L)
    val isPlaying: Boolean get() = player.isPlaying
    /** 是否自然播完（STATE_ENDED；第 6 轮 P1-1：播完态下 isPlaying 恒 false，
     * 须用它与“用户暂停”区分——A8-P1-1 起下一集倒计时只在播完态走）。 */
    val isEnded: Boolean get() = player.playbackState == Player.STATE_ENDED
    val isBuffering: Boolean get() = player.playbackState == Player.STATE_BUFFERING
    /** 是否已加载媒体项（setMediaItem 后、stop 清掉前为真；A8-P1-3：按 Home
     * 时正在缓冲 isPlaying=false，旧实现按“正在播”才进 PiP，缓冲中按 Home
     * 既不进 PiP 也不暂停、稍后出声变无窗口后台音频——改按它进 PiP）。 */
    val hasMediaItem: Boolean get() = player.currentMediaItem != null

    /**
     * 当前已挂的媒体 URL（A12-P2-1：回页时缓冲中的同台直接 play() 续播、
     * 不 stop()+playUrl() 重挂——须先确认播放器里挂的确实是同一条 URL；
     * 未挂媒体项时 null。Uri 往返可能与原串有编码差异，对不上时调用方
     * 只当“不是同 URL”、走原有重播，保守、不误判。 */
    val currentUrl: String? get() = player.currentMediaItem?.localConfiguration?.uri?.toString()

    fun release() {
        player.release()
    }

    fun addListener(listener: Player.Listener) {
        player.addListener(listener)
    }

    fun removeListener(listener: Player.Listener) {
        player.removeListener(listener)
    }

    companion object {
        /** 结构化错误分类（替代 RN 的错误字符串匹配）：SSL / 网络 / 其他。 */
        fun classifyError(error: PlaybackException): PlayerError {
            var cause: Throwable? = error.cause
            while (cause != null) {
                if (cause is SSLException) return PlayerError.Ssl
                if (cause is java.io.IOException) return PlayerError.Network
                cause = cause.cause
            }
            return when (error.errorCode) {
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED -> PlayerError.Network
                else -> PlayerError.Other(error.message)
            }
        }
    }
}
