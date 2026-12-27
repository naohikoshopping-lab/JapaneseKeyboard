package com.kazumaproject.markdownhelperkeyboard.lemino

import com.kazumaproject.markdownhelperkeyboard.lemino.LeminoAutoDictionaryRegistrar.AutoRegisterResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exner 風の自動辞書登録エンジン [LeminoAutoDictionaryRegistrar] の単体テスト。
 */
class LeminoAutoDictionaryRegistrarTest {

    @Test
    fun splitCommit_promotesOnSecondOccurrence() {
        val registrar = LeminoAutoDictionaryRegistrar()
        val t0 = 1_000_000L

        // 1回目: ごうせい(剛性) + りつ(率) → 仮登録 (count=1)
        assertEquals(AutoRegisterResult.Ignored, registrar.onCommit("ごうせい", "剛性", nowMs = t0))
        val first = registrar.onCommit("りつ", "率", textBeforeCursor = "剛性率", nowMs = t0 + 500)
        assertTrue("1回目は CandidateRecorded になるべき: $first", first is AutoRegisterResult.CandidateRecorded)
        first as AutoRegisterResult.CandidateRecorded
        assertEquals("ごうせいりつ", first.reading)
        assertEquals("剛性率", first.surface)
        assertEquals(1, first.count)

        // 別セッションを挟んで2回目 → 自動本登録へ昇格
        registrar.onSessionReset()
        assertEquals(AutoRegisterResult.Ignored, registrar.onCommit("ごうせい", "剛性", nowMs = t0 + 5_000))
        val second = registrar.onCommit("りつ", "率", textBeforeCursor = "剛性率", nowMs = t0 + 5_500)
        assertTrue("2回目は Promoted になるべき: $second", second is AutoRegisterResult.Promoted)
        val entry = (second as AutoRegisterResult.Promoted).entry
        assertEquals("ごうせいりつ", entry.reading)
        assertEquals("剛性率", entry.surface)
        assertEquals(LeminoDictionaryEntry.SOURCE_AUTO_PROMOTED, entry.source)
        assertEquals(LeminoDictionaryEntry.DEFAULT_AUTO_SCORE, entry.posScore)
    }

    @Test
    fun backspaceAssembly_promotesOnSecondOccurrence() {
        val registrar = LeminoAutoDictionaryRegistrar()
        val t0 = 2_000_000L

        // 1回目: さいど(再度) → BS(度) → こうせい(校正) → BS(正) ⇒ さいこう(再校)
        registrar.onCommit("さいど", "再度", nowMs = t0)
        assertEquals(AutoRegisterResult.Ignored, registrar.onBackspace(1, nowMs = t0 + 200))
        registrar.onCommit("こうせい", "校正", nowMs = t0 + 500)
        val first = registrar.onBackspace(
            deleteCount = 1,
            textBeforeCursorAfterDelete = "再校",
            nowMs = t0 + 800,
        )
        assertTrue("1回目は CandidateRecorded になるべき: $first", first is AutoRegisterResult.CandidateRecorded)
        first as AutoRegisterResult.CandidateRecorded
        assertEquals("さいこう", first.reading)
        assertEquals("再校", first.surface)
        assertEquals(1, first.count)

        // 2回目 → Promoted
        registrar.onSessionReset()
        registrar.onCommit("さいど", "再度", nowMs = t0 + 4_000)
        registrar.onBackspace(1, nowMs = t0 + 4_200)
        registrar.onCommit("こうせい", "校正", nowMs = t0 + 4_500)
        val second = registrar.onBackspace(
            deleteCount = 1,
            textBeforeCursorAfterDelete = "再校",
            nowMs = t0 + 4_800,
        )
        assertTrue("2回目は Promoted になるべき: $second", second is AutoRegisterResult.Promoted)
        val entry = (second as AutoRegisterResult.Promoted).entry
        assertEquals("さいこう", entry.reading)
        assertEquals("再校", entry.surface)
    }

    @Test
    fun guards_rejectDisallowedInputs() {
        val registrar = LeminoAutoDictionaryRegistrar()
        val t0 = 3_000_000L

        // パスワード欄・シークレットモード（allowed=false）は記録せずバッファもクリア
        registrar.onCommit("ごうせい", "剛性", nowMs = t0, allowed = true)
        assertEquals(AutoRegisterResult.Ignored, registrar.onCommit("りつ", "率", nowMs = t0 + 200, allowed = false))
        assertTrue(registrar.exportState().isEmpty())

        // 数字のみ
        registrar.onCommit("いちに", "12", nowMs = t0 + 1_000)
        assertEquals(AutoRegisterResult.Ignored, registrar.onCommit("さんよん", "34", nowMs = t0 + 1_200))

        // 助詞付き
        registrar.onSessionReset()
        registrar.onCommit("ごうせい", "剛性", nowMs = t0 + 2_000)
        assertEquals(AutoRegisterResult.Ignored, registrar.onCommit("は", "は", nowMs = t0 + 2_200))

        // ひらがなのみ
        registrar.onSessionReset()
        registrar.onCommit("あいう", "あいう", nowMs = t0 + 3_000)
        assertEquals(AutoRegisterResult.Ignored, registrar.onCommit("えお", "えお", nowMs = t0 + 3_200))

        // カーソル移動後は結合しない
        registrar.onSessionReset()
        registrar.onCommit("ごうせい", "剛性", nowMs = t0 + 4_000)
        registrar.onCursorMoved()
        assertEquals(AutoRegisterResult.Ignored, registrar.onCommit("りつ", "率", nowMs = t0 + 4_200))

        // 15秒超経過後は結合しない
        registrar.onSessionReset()
        registrar.onCommit("ごうせい", "剛性", nowMs = t0 + 10_000)
        assertEquals(
            AutoRegisterResult.Ignored,
            registrar.onCommit("りつ", "率", nowMs = t0 + 10_000 + LeminoAutoDictionaryRegistrar.SESSION_WINDOW_MS + 1),
        )

        assertTrue(registrar.exportState().isEmpty())
    }
}
