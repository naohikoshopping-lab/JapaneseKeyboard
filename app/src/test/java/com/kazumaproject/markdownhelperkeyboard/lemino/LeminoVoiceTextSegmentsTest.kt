package com.kazumaproject.markdownhelperkeyboard.lemino

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LeminoVoiceTextSegmentsTest {

    @Test
    fun normalizeBeforeSplit_convertsRebarPitchNotation() {
        assertEquals(
            "D13@200",
            LeminoVoiceTextSegments.normalizeBeforeSplit("D13・アット200"),
        )
        assertEquals(
            "D16@150",
            LeminoVoiceTextSegments.normalizeBeforeSplit("D16 アット 150"),
        )
    }

    @Test
    fun splitForReconversion_protectsRegisteredTermsAsciiAndKatakana() {
        val protectedTerms = setOf("剛性率", "偏心率")
        val segments = LeminoVoiceTextSegments.splitForReconversion(
            rawText = "中等と中脚の剛性率と偏心率をチェックして。D13・アット200",
            protectedTerms = protectedTerms,
        )

        val reconvertTexts = segments.filter { it.shouldReconvert }.map { it.text }
        val protectedTexts = segments.filterNot { it.shouldReconvert }.map { it.text }

        assertTrue(reconvertTexts.contains("中等と中脚の"))
        assertTrue(protectedTexts.any { it.contains("剛性率") })
        assertTrue(protectedTexts.any { it.contains("偏心率") })
        assertTrue(protectedTexts.any { it.contains("チェック") })
        assertTrue(protectedTexts.any { it.contains("D13@200") })
    }

    @Test
    fun splitForReconversion_skipsPureHiraganaSegments() {
        val segments = LeminoVoiceTextSegments.splitForReconversion(
            rawText = "あしたよろしくおねがいします",
            protectedTerms = emptySet(),
        )
        assertTrue(segments.none { it.shouldReconvert })
    }

    @Test
    fun isSafeReconversionCandidate_rejectsExtremeLengthChanges() {
        assertTrue(LeminoVoiceTextSegments.isSafeReconversionCandidate("中等と中脚", "柱頭と柱脚"))
        assertFalse(LeminoVoiceTextSegments.isSafeReconversionCandidate("中等と中脚", ""))
        assertFalse(LeminoVoiceTextSegments.isSafeReconversionCandidate("中等と中脚", "柱"))
        assertFalse(LeminoVoiceTextSegments.isSafeReconversionCandidate("中", "あいうえおかきくけこ"))
    }

    @Test
    fun shouldAcceptVoiceResult_validatesRequestIdSafely() {
        assertTrue(LeminoVoiceBubbleContract.shouldAcceptVoiceResult("abc", "abc"))
        assertTrue(LeminoVoiceBubbleContract.shouldAcceptVoiceResult(null, "abc"))
        assertTrue(LeminoVoiceBubbleContract.shouldAcceptVoiceResult("abc", ""))
        assertFalse(LeminoVoiceBubbleContract.shouldAcceptVoiceResult("abc", "xyz"))
    }
}
