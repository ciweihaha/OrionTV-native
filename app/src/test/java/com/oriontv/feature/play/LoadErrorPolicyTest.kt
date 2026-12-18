package com.oriontv.feature.play

import androidx.media3.common.C
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LoadErrorPolicyTest {

    @Test
    fun `manifest and media loads retry more than media3 default`() {
        // 第 100 轮：默认只重试 3 次、退避 0/1/2 秒，直播清单刷新一抖就
        // 烧完、缓冲耗尽断流（播约 40 多秒自动断）；清单/分片/渐进直播
        // 改 6 次，其余数据类型沿用默认 3 次。
        assertEquals(6, ResilientLoadErrorHandlingPolicy.minimumRetryCount(C.DATA_TYPE_MANIFEST))
        assertEquals(6, ResilientLoadErrorHandlingPolicy.minimumRetryCount(C.DATA_TYPE_MEDIA))
        assertEquals(
            6,
            ResilientLoadErrorHandlingPolicy.minimumRetryCount(C.DATA_TYPE_MEDIA_PROGRESSIVE_LIVE),
        )
        assertEquals(3, ResilientLoadErrorHandlingPolicy.minimumRetryCount(C.DATA_TYPE_UNKNOWN))
        assertEquals(
            3,
            ResilientLoadErrorHandlingPolicy.minimumRetryCount(C.DATA_TYPE_MEDIA_INITIALIZATION),
        )
    }

    @Test
    fun `retry delay grows and caps at eight seconds`() {
        // 第 100 轮：退避 1/2/3/5/8 秒（窗口约 19 秒）扛上游毛刺，封顶 8 秒
        // 不无限拉长；errorCount 小于 1 按第 1 次算。
        assertEquals(1_000L, ResilientLoadErrorHandlingPolicy.retryDelayMs(0))
        assertEquals(1_000L, ResilientLoadErrorHandlingPolicy.retryDelayMs(1))
        assertEquals(2_000L, ResilientLoadErrorHandlingPolicy.retryDelayMs(2))
        assertEquals(3_000L, ResilientLoadErrorHandlingPolicy.retryDelayMs(3))
        assertEquals(5_000L, ResilientLoadErrorHandlingPolicy.retryDelayMs(4))
        assertEquals(8_000L, ResilientLoadErrorHandlingPolicy.retryDelayMs(5))
        assertEquals(8_000L, ResilientLoadErrorHandlingPolicy.retryDelayMs(99))
    }

    @Test
    fun `http timeouts and rebuffer threshold are relaxed for live`() {
        // 第 100 轮：HTTP 连接/读超时由默认 8 秒放宽到 15 秒（清单经
        // Worker 转发、家里网络慢）；重缓冲门槛 3 秒低于默认 5 秒，
        // 实时流卡一下更快续播。
        assertEquals(15_000, ResilientLoadErrorHandlingPolicy.HTTP_CONNECT_TIMEOUT_MS)
        assertEquals(15_000, ResilientLoadErrorHandlingPolicy.HTTP_READ_TIMEOUT_MS)
        assertTrue(ResilientLoadErrorHandlingPolicy.BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS < 5_000)
        assertTrue(ResilientLoadErrorHandlingPolicy.BUFFER_FOR_PLAYBACK_MS > 0)
    }
}
