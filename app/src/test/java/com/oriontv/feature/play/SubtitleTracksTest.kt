package com.oriontv.feature.play

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleTracksTest {

    private fun track(label: String, language: String?, group: Int = 0, index: Int = 0) =
        SubtitleTrackInfo(label = label, language = language, groupIndex = group, trackIndex = index)

    @Test
    fun `preferred track is Chinese by language code`() {
        val tracks = listOf(
            track("English", "eng"),
            track("", "chi"),
            track("", "en"),
        )
        assertEquals(1, choosePreferredSubtitleTrack(tracks))
    }

    @Test
    fun `preferred track accepts zh variants and label Chinese`() {
        assertEquals(0, choosePreferredSubtitleTrack(listOf(track("", "zh-CN"))))
        assertEquals(0, choosePreferredSubtitleTrack(listOf(track("", "zho"))))
        // 语言码缺失时 label 里写明中文也认
        assertEquals(0, choosePreferredSubtitleTrack(listOf(track("中文字幕", null))))
        assertEquals(0, choosePreferredSubtitleTrack(listOf(track("Chinese", null))))
    }

    @Test
    fun `preferred track falls back to English then first`() {
        assertEquals(0, choosePreferredSubtitleTrack(listOf(track("", "eng"), track("", "fra"))))
        assertEquals(0, choosePreferredSubtitleTrack(listOf(track("", "fra"), track("", "deu"))))
        assertNull(choosePreferredSubtitleTrack(emptyList()))
    }

    @Test
    fun `display name prefers label then language`() {
        assertEquals("中文字幕", subtitleDisplayName(track("中文字幕", "zh")))
        assertEquals("中文", subtitleDisplayName(track("", "zh-CN")))
        assertEquals("English", subtitleDisplayName(track("", "eng")))
        assertEquals("字幕", subtitleDisplayName(track("", null)))
        assertEquals("fra", subtitleDisplayName(track("", "fra")))
    }

    @Test
    fun `cycle goes off then tracks in order then off`() {
        val tracks = listOf(track("中文", "zh"), track("English", "en"))
        assertEquals(0, nextSubtitleSelection(tracks, null))
        assertEquals(1, nextSubtitleSelection(tracks, 0))
        assertNull(nextSubtitleSelection(tracks, 1))
        assertNull(nextSubtitleSelection(emptyList(), null))
        // 当前选中已失效（换片后下标越界）时从第 1 条开始，不直接跳到关
        assertEquals(0, nextSubtitleSelection(tracks, 5))
        assertEquals(0, nextSubtitleSelection(tracks, -1))
    }

    @Test
    fun `button label covers no tracks off and selected`() {
        assertEquals("字幕：无字幕", subtitleButtonLabel(emptyList(), null))
        val tracks = listOf(track("中文", "zh"), track("English", "en"))
        assertEquals("字幕：关", subtitleButtonLabel(tracks, null))
        assertEquals("字幕：中文", subtitleButtonLabel(tracks, 0))
        assertEquals("字幕：English", subtitleButtonLabel(tracks, 1))
        assertEquals("字幕：关", subtitleButtonLabel(tracks, 9))
    }

    @Test
    fun `refresh auto picks Chinese on first tracks`() {
        val tracks = listOf(track("English", "en"), track("中文", "zh"))
        val decision = resolveSubtitleRefresh(
            oldTracks = emptyList(), oldSelectedIndex = null,
            newTracks = tracks, manualChoice = false, lastApplied = null,
        )
        assertEquals(1, decision.selectedIndex)
        assertEquals(tracks[1], decision.trackToApply)
        assertTrue(decision.shouldApply)
    }

    @Test
    fun `refresh does not reapply the same track`() {
        val tracks = listOf(track("中文", "zh"))
        val decision = resolveSubtitleRefresh(
            oldTracks = tracks, oldSelectedIndex = 0,
            newTracks = tracks, manualChoice = false, lastApplied = tracks[0],
        )
        assertEquals(0, decision.selectedIndex)
        assertFalse(decision.shouldApply)
    }

    @Test
    fun `refresh keeps manual choice when track still present`() {
        val old = listOf(track("中文", "zh", group = 0, index = 0), track("English", "en", group = 1, index = 0))
        // 顺序变了（新片的组顺序不同），按 label + 语言重映射到新下标
        val new = listOf(track("English", "en", group = 0, index = 0), track("中文", "zh", group = 1, index = 0))
        val decision = resolveSubtitleRefresh(
            oldTracks = old, oldSelectedIndex = 1,
            newTracks = new, manualChoice = true, lastApplied = old[1],
        )
        assertEquals(0, decision.selectedIndex)
        assertEquals(new[0], decision.trackToApply)
        assertTrue(decision.shouldApply)
    }

    @Test
    fun `refresh turns subtitles off when manual track disappears`() {
        val old = listOf(track("中文", "zh"))
        val new = listOf(track("English", "en"))
        val decision = resolveSubtitleRefresh(
            oldTracks = old, oldSelectedIndex = 0,
            newTracks = new, manualChoice = true, lastApplied = old[0],
        )
        assertNull(decision.selectedIndex)
        assertNull(decision.trackToApply)
        assertTrue(decision.shouldApply)
    }

    @Test
    fun `refresh re-picks preferred when auto track disappears`() {
        val old = listOf(track("中文", "zh"))
        val new = listOf(track("English", "en"), track("法语", "fra"))
        val decision = resolveSubtitleRefresh(
            oldTracks = old, oldSelectedIndex = 0,
            newTracks = new, manualChoice = false, lastApplied = old[0],
        )
        assertEquals(0, decision.selectedIndex)
        assertTrue(decision.shouldApply)
    }

    @Test
    fun `refresh with no tracks only applies when something was applied`() {
        val applied = resolveSubtitleRefresh(
            oldTracks = listOf(track("中文", "zh")), oldSelectedIndex = 0,
            newTracks = emptyList(), manualChoice = false, lastApplied = track("中文", "zh"),
        )
        assertNull(applied.selectedIndex)
        assertTrue(applied.shouldApply)
        val nothingApplied = resolveSubtitleRefresh(
            oldTracks = emptyList(), oldSelectedIndex = null,
            newTracks = emptyList(), manualChoice = false, lastApplied = null,
        )
        assertNull(nothingApplied.selectedIndex)
        assertFalse(nothingApplied.shouldApply)
    }

    @Test
    fun `external track is found by file name label`() {
        // 第 85 轮：外挂轨以文件名作 label 挂在媒体项上，按 label 认它。
        val tracks = listOf(
            track("中文", "zh", group = 0, index = 0),
            track("movie.2026.srt", "zh", group = 1, index = 0),
        )
        assertEquals(tracks[1], findExternalSubtitleTrack(tracks, "movie.2026.srt"))
        assertNull(findExternalSubtitleTrack(tracks, "other.srt"))
        assertNull(findExternalSubtitleTrack(emptyList(), "movie.2026.srt"))
    }

    @Test
    fun `external track applies once per mount and not after manual override`() {
        // 第 85 轮：挂外挂字幕时 TEXT 型被禁用，外挂轨须显式下发选中；
        // 本轮挂载下发过一次后不再抢（用户手动切内嵌/关字幕优先）。
        val tracks = listOf(
            track("中文", "zh", group = 0, index = 0),
            track("movie.srt", "zh", group = 1, index = 0),
        )
        assertEquals(tracks[1], externalSubtitleTrackToApply(tracks, "movie.srt", externalApplied = false))
        assertNull(externalSubtitleTrackToApply(tracks, "movie.srt", externalApplied = true))
        // 外挂轨还没出现在轨道表（字幕文件未加载完）时不下发，等下一次轨道更新。
        assertNull(externalSubtitleTrackToApply(listOf(tracks[0]), "movie.srt", externalApplied = false))
    }

    @Test
    fun `external subtitle file support and mime types`() {
        // 第 76 轮 v2.0.15：外挂字幕扩展名与 Media3 MIME 类型映射。
        assertTrue(isSupportedSubtitleFile("movie.srt"))
        assertTrue(isSupportedSubtitleFile("movie.ASS"))
        assertTrue(isSupportedSubtitleFile("movie.vtt"))
        assertTrue(isSupportedSubtitleFile("movie.ttml"))
        assertFalse(isSupportedSubtitleFile("movie.txt"))
        assertFalse(isSupportedSubtitleFile("movie.zip"))
        assertFalse(isSupportedSubtitleFile("movie"))
        assertEquals("application/x-subrip", subtitleMimeType("a.srt"))
        assertEquals("text/vtt", subtitleMimeType("a.vtt"))
        assertEquals("text/x-ssa", subtitleMimeType("a.ass"))
        assertEquals("text/x-ssa", subtitleMimeType("a.ssa"))
        assertEquals("application/ttml+xml", subtitleMimeType("a.ttml"))
        assertNull(subtitleMimeType("a.txt"))
        assertNull(subtitleMimeType("a.zip"))
        assertTrue(isSubtitleZip("subs.zip"))
        assertTrue(isSubtitleZip("SUBS.ZIP"))
        assertFalse(isSubtitleZip("subs.srt"))
        // 第 106 轮：下载链接名带查询串/片段、带路径仍认得出；
        // 无点文件名恰好叫 srt/zip、只有扩展名的隐藏名不再误认。
        assertTrue(isSupportedSubtitleFile("movie.srt?token=abc"))
        assertTrue(isSupportedSubtitleFile("subs/movie.ASS#frag"))
        assertTrue(isSubtitleZip("downloads\\subs.zip?x=1"))
        assertEquals("application/x-subrip", subtitleMimeType("movie.srt?token=abc"))
        assertFalse(isSupportedSubtitleFile("srt"))
        assertFalse(isSubtitleZip("zip"))
        assertFalse(isSupportedSubtitleFile(".srt"))
        assertNull(subtitleMimeType("srt"))
    }
}
