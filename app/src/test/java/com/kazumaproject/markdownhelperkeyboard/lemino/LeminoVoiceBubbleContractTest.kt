package com.kazumaproject.markdownhelperkeyboard.lemino

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LeminoVoiceBubbleContractTest {

    @Test
    fun `選択範囲がある場合はカーソル直前の文より選択範囲を優先する`() {
        val target = LeminoVoiceBubbleContract.extractRewriteTarget(
            selectedText = "明日お時間ありますか",
            textBeforeCursor = "お世話になっております。別の文章です。",
        )
        assertEquals(
            LeminoVoiceBubbleContract.RewriteTarget("明日お時間ありますか", isSelection = true),
            target,
        )
    }

    @Test
    fun `未選択時は最後の句点より後ろの文を抽出する`() {
        val target = LeminoVoiceBubbleContract.extractRewriteTarget(
            selectedText = "",
            textBeforeCursor = "今日は晴れですね。明日は会議がある",
        )
        assertEquals(
            LeminoVoiceBubbleContract.RewriteTarget("明日は会議がある", isSelection = false),
            target,
        )
    }

    @Test
    fun `末尾が句点で終わっている場合はその文全体を含める`() {
        val target = LeminoVoiceBubbleContract.extractRewriteTarget(
            selectedText = null,
            textBeforeCursor = "よろしくお願いします。\n資料を送ります。",
        )
        assertEquals(
            LeminoVoiceBubbleContract.RewriteTarget("資料を送ります。", isSelection = false),
            target,
        )
    }

    @Test
    fun `選択もカーソル直前も空ならnullを返す`() {
        assertNull(LeminoVoiceBubbleContract.extractRewriteTarget("", "   "))
    }

    @Test
    fun `置換安全性チェックは期待テキストと完全一致するときだけtrueを返す`() {
        assertTrue(LeminoVoiceBubbleContract.canReplaceBeforeCursor("あいうえお", "あいうえお"))
        assertFalse(LeminoVoiceBubbleContract.canReplaceBeforeCursor("あいうえか", "あいうえお"))
        assertFalse(LeminoVoiceBubbleContract.canReplaceBeforeCursor(null, "あいうえお"))
    }

    @Test
    fun `保留テキストは有効期限内かつ非空のときだけ有効になる`() {
        val pending = LeminoVoiceBubbleContract.PendingInsert(
            text = "音声入力テスト",
            createdAtMs = 1_000L,
        )
        assertTrue(LeminoVoiceBubbleContract.isPendingInsertValid(pending, nowMs = 1_000L, ttlMs = 30_000L))
        assertTrue(LeminoVoiceBubbleContract.isPendingInsertValid(pending, nowMs = 31_000L, ttlMs = 30_000L))
        assertFalse(LeminoVoiceBubbleContract.isPendingInsertValid(pending, nowMs = 31_001L, ttlMs = 30_000L))
        assertFalse(LeminoVoiceBubbleContract.isPendingInsertValid(pending, nowMs = 999L, ttlMs = 30_000L))
        assertFalse(LeminoVoiceBubbleContract.isPendingInsertValid(null, nowMs = 1_000L, ttlMs = 30_000L))
        assertFalse(
            LeminoVoiceBubbleContract.isPendingInsertValid(
                LeminoVoiceBubbleContract.PendingInsert("", 1_000L),
                nowMs = 1_000L,
                ttlMs = 30_000L,
            ),
        )
    }
}
