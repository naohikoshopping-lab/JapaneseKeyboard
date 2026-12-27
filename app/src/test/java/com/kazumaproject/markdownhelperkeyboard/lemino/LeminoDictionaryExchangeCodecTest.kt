package com.kazumaproject.markdownhelperkeyboard.lemino

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * [LeminoDictionaryExchangeCodec] と同梱プリセット辞書 JSON の単体テスト。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LeminoDictionaryExchangeCodecTest {

    @Test
    fun jsonRoundTrip_preservesEntries() {
        val original = listOf(
            LeminoDictionaryEntry(
                reading = "ちゅうとう",
                surface = "柱頭",
                pos = "名詞",
                posIndex = 0,
                posScore = 1000,
                registeredAt = "2026-12-27T00:00:00Z",
                source = LeminoDictionaryEntry.SOURCE_PRESET,
            ),
            LeminoDictionaryEntry(
                reading = "さいこう",
                surface = "再校",
                pos = "名詞",
                posIndex = 0,
                posScore = 1500,
                registeredAt = "2026-12-27T01:00:00Z",
                source = LeminoDictionaryEntry.SOURCE_AUTO_PROMOTED,
            ),
        )
        val encoded = LeminoDictionaryExchangeCodec.encodeJson(original)
        val decoded = LeminoDictionaryExchangeCodec.decodeAuto(encoded)
        assertEquals(original, decoded)
    }

    @Test
    fun tsvRoundTrip_andSimpleTwoColumnImport() {
        val original = listOf(
            LeminoDictionaryEntry(
                reading = "ごうせいりつ",
                surface = "剛性率",
                pos = "名詞",
                posIndex = 0,
                posScore = 1500,
                registeredAt = "2026-12-27T00:00:00Z",
                source = LeminoDictionaryEntry.SOURCE_AUTO_PROMOTED,
            )
        )
        val tsv = LeminoDictionaryExchangeCodec.encodeTsv(original)
        assertEquals(original, LeminoDictionaryExchangeCodec.decodeAuto(tsv))

        val simple = "ちゅうとう\t柱頭\n# comment\nはいきん\t配筋\t名詞\n"
        val parsed = LeminoDictionaryExchangeCodec.decodeTsv(simple)
        assertEquals(2, parsed.size)
        assertEquals("ちゅうとう", parsed[0].reading)
        assertEquals("柱頭", parsed[0].surface)
        assertEquals("はいきん", parsed[1].reading)
        assertEquals("配筋", parsed[1].surface)
    }

    @Test
    fun bundledPresetVocabulary_containsRequiredTermsWithoutMisrecognizedKanji() {
        val candidates = listOf(
            File("src/main/assets/lemino/preset_vocabulary.json"),
            File("app/src/main/assets/lemino/preset_vocabulary.json"),
        )
        val presetFile = candidates.firstOrNull { it.isFile }
            ?: error("preset_vocabulary.json が見つかりません: ${candidates.map { it.absolutePath }}")

        val entries = LeminoDictionaryExchangeCodec.decodeJson(presetFile.readText(Charsets.UTF_8))
        assertTrue("プリセット語数が想定より少なすぎます: ${entries.size}", entries.size >= 56)

        val hiraOnly = Regex("^[\\u3041-\\u3096\\u30FC]+$")
        entries.forEach { entry ->
            assertTrue("ひらがな・長音以外の読みが含まれています: $entry", hiraOnly.matches(entry.reading))
            assertEquals("プリセットの優先スコアは 1000 であるべき: $entry", 1000, entry.posScore)
        }

        val bySurface = entries.groupBy { it.surface }
        val required = mapOf(
            "柱頭" to "ちゅうとう",
            "配筋" to "はいきん",
            "剛性率" to "ごうせいりつ",
            "偏心率" to "へんしんりつ",
            "保有水平耐力" to "ほゆうすいへいたいりょく",
            "層間変形角" to "そうかんへんけいかく",
        )
        required.forEach { (surface, expectedReading) ->
            val matched = bySurface[surface].orEmpty()
            assertTrue("必須用語 '$surface' が含まれていません", matched.any { it.reading == expectedReading })
        }

        // 音声認識の誤変換漢字が読みとして混入していないことを確認
        val forbiddenReadings = setOf("中東", "背筋", "拝金", "変身率", "返信率", "聖書")
        assertFalse(entries.any { it.reading in forbiddenReadings })
    }
}
