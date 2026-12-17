package com.oriontv.feature.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RowPagingTest {

    private fun item(title: String) = HomeRowItem(id = title, source = "agg", title = title, poster = "")

    @Test
    fun `cms starts at page 2 and advances by one`() {
        val state = RowPagingState(RowSource.CMS, cmsType = 1)
        assertEquals(2, state.nextCursor)
        assertTrue(state.canLoadMore())
        state.onLoadStarted()
        assertFalse(state.canLoadMore())
        state.onPageLoaded(state.advanceCursor(2))
        assertEquals(3, state.nextCursor)
        assertTrue(state.canLoadMore())
    }

    @Test
    fun `douban starts at offset 20 and advances by page size`() {
        val state = RowPagingState(RowSource.DOUBAN, doubanType = "movie", doubanTag = "热门")
        assertEquals(20, state.nextCursor)
        state.onPageLoaded(state.advanceCursor(20))
        assertEquals(40, state.nextCursor)
        assertEquals(40, state.advanceCursor(20))
    }

    @Test
    fun `one empty page does not end pagination, two in a row do`() {
        val state = RowPagingState(RowSource.CMS, cmsType = 2)
        state.onLoadStarted()
        state.onEmptyPage(state.advanceCursor(2))
        assertTrue(state.hasMore)
        assertTrue(state.canLoadMore())
        assertEquals(3, state.nextCursor)
        state.onLoadStarted()
        state.onEmptyPage(state.advanceCursor(3))
        assertFalse(state.hasMore)
        assertFalse(state.canLoadMore())
    }

    @Test
    fun `failed load keeps hasMore and cursor for retry`() {
        val state = RowPagingState(RowSource.CMS, cmsType = 1)
        state.onLoadStarted()
        state.onLoadFailed()
        assertTrue(state.hasMore)
        assertTrue(state.canLoadMore())
        assertEquals(2, state.nextCursor)
        state.onLoadStarted()
        state.onPageLoaded(state.advanceCursor(2))
        assertEquals(3, state.nextCursor)
    }

    @Test
    fun `empty page after success resets consecutive count on next success`() {
        val state = RowPagingState(RowSource.DOUBAN, doubanType = "tv", doubanTag = "热门")
        state.onLoadStarted()
        state.onEmptyPage(state.advanceCursor(20))
        assertEquals(1, state.consecutiveEmptyPages)
        state.onLoadStarted()
        state.onPageLoaded(state.advanceCursor(40))
        assertEquals(0, state.consecutiveEmptyPages)
        assertTrue(state.hasMore)
    }

    @Test
    fun `chain loop must not gate on canLoadMore after load started`() {
        // H12-P1-1：第 12 轮——loadMore() 入口已同步调 onLoadStarted() 拦并发
        // 调用，此时 canLoadMore() 恒为假；链式续取的循环条件只能看 hasMore，
        // 用 canLoadMore() 会一次都不进、整页取数成死代码，且 isLoading 永久
        // 置真、该行此后永不分页（PR #29 的分类分页功能实际完全没跑起来）。
        val state = RowPagingState(RowSource.CMS, cmsType = 1)
        state.onLoadStarted()
        assertFalse(state.canLoadMore())
        assertTrue(state.hasMore)
        // 空页后状态机清掉 isLoading，hasMore 仍真，链式续取可继续。
        state.onEmptyPage(state.advanceCursor(2))
        assertTrue(state.canLoadMore())
        assertTrue(state.hasMore)
    }

    @Test
    fun `shouldLoadMore fires near the end only`() {
        val state = RowPagingState(RowSource.CMS, cmsType = 1)
        assertFalse(state.shouldLoadMore(0, 20))
        assertFalse(state.shouldLoadMore(16, 20))
        assertTrue(state.shouldLoadMore(17, 20))
        assertTrue(state.shouldLoadMore(19, 20))
        assertFalse(state.shouldLoadMore(0, 0))
        state.onLoadStarted()
        assertFalse(state.shouldLoadMore(19, 20))
    }

    @Test
    fun `appendPageItems dedupes against existing by normalized title`() {
        val existing = listOf(item("庆余年"), item("繁花"))
        val page = listOf(item("庆 余 年"), item("漫长的季节"), item("繁花"))
        val merged = appendPageItems(existing, page)
        assertEquals(listOf("庆余年", "繁花", "漫长的季节"), merged.map { it.title })
    }

    @Test
    fun `appendPageItems dedupes within the new page`() {
        val merged = appendPageItems(emptyList(), listOf(item("A"), item("A"), item("B")))
        assertEquals(listOf("A", "B"), merged.map { it.title })
    }

    @Test
    fun `duplicate pages chain until three in a row end pagination`() {
        // 第 99 轮：整页全重复零新增时链式续取，连续 3 页才停；成功页清零。
        val state = RowPagingState(RowSource.CMS, cmsType = 1)
        state.onLoadStarted(); state.onDuplicatePage(state.advanceCursor(2))
        assertTrue(state.hasMore); assertEquals(3, state.nextCursor)
        state.onLoadStarted(); state.onDuplicatePage(state.advanceCursor(3))
        assertTrue(state.hasMore)
        state.onLoadStarted(); state.onPageLoaded(state.advanceCursor(4))
        assertEquals(0, state.consecutiveDuplicatePages)
        repeat(3) { i ->
            state.onLoadStarted(); state.onDuplicatePage(state.advanceCursor(5 + i))
        }
        assertFalse(state.hasMore); assertFalse(state.canLoadMore())
    }

    @Test
    fun `cap reached stops pagination`() {
        val state = RowPagingState(RowSource.DOUBAN, doubanType = "movie", doubanTag = "热门")
        state.onLoadStarted(); state.onCapReached()
        assertFalse(state.hasMore); assertFalse(state.isLoading)
    }

    @Test
    fun `appendPageItems caps row at MAX_ROW_ITEMS`() {
        val existing = (1..MAX_ROW_ITEMS - 1).map { item("片$it") }
        val merged = appendPageItems(existing, listOf(item("新片甲"), item("新片乙")))
        assertEquals(MAX_ROW_ITEMS, merged.size)
        assertEquals("新片甲", merged.last().title)
        // 已达上限再追加零新增（loadMore 据此停分页）。
        assertEquals(MAX_ROW_ITEMS, appendPageItems(merged, listOf(item("新片丙"))).size)
    }

    @Test
    fun `normalizeTitle fast path matches legacy result`() {
        assertEquals("庆余年", normalizeTitle("庆余年"))
        assertEquals("庆余年", normalizeTitle(" 庆 余 年 "))
        assertEquals("abc", normalizeTitle("Ab C"))
        assertEquals("", normalizeTitle(""))
    }

    @Test
    fun `appendPageItems empty page returns existing unchanged`() {
        val existing = listOf(item("A"))
        assertEquals(existing, appendPageItems(existing, emptyList()))
    }
}
