package com.kazumaproject.markdownhelperkeyboard.lemino

import com.kazumaproject.markdownhelperkeyboard.user_dictionary.database.UserWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LeminoDictionaryDiffTest {

    @Test
    fun compute_filtersExistingAndInFileDuplicates() {
        val existing = listOf(
            UserWord(id = 1, word = "柱頭", reading = "ちゅうとう", posIndex = 0, posScore = 1000),
            UserWord(id = 2, word = "配筋", reading = "はいきん", posIndex = 0, posScore = 1000),
        )
        val candidates = listOf(
            UserWord(id = 10, word = "柱頭", reading = "ちゅうとう", posIndex = 0, posScore = 4000),
            UserWord(id = 11, word = "杭頭", reading = "くいとう", posIndex = 0, posScore = 4000),
            UserWord(id = 12, word = "杭頭", reading = "くいとう", posIndex = 0, posScore = 4000),
            UserWord(id = 13, word = "小梁", reading = "こばり", posIndex = 0, posScore = 4000),
        )

        val diff = LeminoDictionaryDiff.compute(existing, candidates)

        assertEquals(2, diff.newCount)
        assertEquals(2, diff.duplicateCount)
        assertEquals(4, diff.totalCandidateCount)
        assertEquals(listOf("杭頭", "小梁"), diff.newWords.map { it.word })
        assertTrue(diff.newWords.all { it.id == 0 })
    }

    @Test
    fun compute_allowsSameReadingDifferentSurface() {
        val existing = listOf(
            UserWord(id = 1, word = "継手", reading = "つぎて", posIndex = 0, posScore = 1000),
        )
        val candidates = listOf(
            UserWord(id = 0, word = "継ぎ手", reading = "つぎて", posIndex = 0, posScore = 1000),
        )

        val diff = LeminoDictionaryDiff.compute(existing, candidates)

        assertEquals(1, diff.newCount)
        assertEquals(0, diff.duplicateCount)
        assertEquals("継ぎ手", diff.newWords.first().word)
    }

    @Test
    fun formatPreviewMessage_includesCountsAndSamples() {
        val diff = LeminoDictionaryDiff.DiffResult(
            newWords = listOf(
                UserWord(id = 0, word = "杭頭", reading = "くいとう", posIndex = 0, posScore = 1000),
                UserWord(id = 0, word = "伏図", reading = "ふせず", posIndex = 0, posScore = 1000),
            ),
            duplicateCount = 3,
            totalCandidateCount = 5,
        )

        val message = LeminoDictionaryDiff.formatPreviewMessage(diff, maxSamples = 1)

        assertTrue(message.contains("新規追加: 2 件"))
        assertTrue(message.contains("重複スキップ: 3 件"))
        assertTrue(message.contains("・杭頭（くいとう）"))
        assertTrue(message.contains("…ほか 1 件"))
    }
}
