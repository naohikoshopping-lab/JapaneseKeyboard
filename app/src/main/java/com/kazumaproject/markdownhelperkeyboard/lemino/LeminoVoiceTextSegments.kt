package com.kazumaproject.markdownhelperkeyboard.lemino

/**
 * Kirinki（オフライン音声認識）の出力テキストを、
 * 「保護して触らない区間」と「読み戻し＋nazunaで再変換する区間」へ安全に分割する純粋ロジック。
 */
data class VoiceTextSegment(
    val text: String,
    val shouldReconvert: Boolean,
)

object LeminoVoiceTextSegments {

    private val rebarPitchRegex = Regex("""D(\d+)[・\s]*アット[・\s]*(\d+)""")
    private val asciiTokenRegex = Regex("""[A-Za-z0-9@._/%+-]+""")
    private val katakanaRunRegex = Regex("""[ァ-ヶー]{2,}""")

    private const val PROTECTED_PUNCT_AND_SYMBOLS =
        "。、！？・,.!?;:\n\r\t ()（）「」『』[]【】{}｛｝<>＜＞\"'\"”’"

    /**
     * 表記ゆれを安全な範囲で事前正規化する（例: D13・アット200 -> D13@200）。
     */
    fun normalizeBeforeSplit(rawText: String): String {
        if (rawText.isBlank()) return rawText
        return rebarPitchRegex.replace(rawText) { m ->
            "D${m.groupValues[1]}@${m.groupValues[2]}"
        }
    }

    /**
     * テキストを保護セグメントと再変換対象セグメントに分割する。
     *
     * 保護対象:
     * - ユーザー辞書（建築プリセット＋Exnerインポート語）に2文字以上でそのまま一致する語
     * - 句読点・改行・空白・括弧・記号
     * - 英数字・記号トークン（例: D13@200, RC）
     * - 2文字以上のカタカナ語（例: チェック）
     * - 漢字を1文字も含まない純ひらがな区間
     */
    fun splitForReconversion(
        rawText: String,
        protectedTerms: Set<String> = emptySet(),
    ): List<VoiceTextSegment> {
        val text = normalizeBeforeSplit(rawText)
        if (text.isEmpty()) return emptyList()

        val len = text.length
        val protectedMask = BooleanArray(len)

        // 1. 登録済み表記（2文字以上）を最長優先で保護
        val sortedTerms = protectedTerms
            .asSequence()
            .map { it.trim() }
            .filter { it.length >= 2 }
            .distinct()
            .sortedByDescending { it.length }
            .toList()

        for (term in sortedTerms) {
            markAllOccurrences(text, term, protectedMask)
        }

        // 2. 句読点・改行・空白・括弧・記号を保護
        for (i in 0 until len) {
            val ch = text[i]
            if (ch.isWhitespace() || PROTECTED_PUNCT_AND_SYMBOLS.indexOf(ch) >= 0) {
                protectedMask[i] = true
            }
        }

        // 3. 英数字・記号トークンを保護
        asciiTokenRegex.findAll(text).forEach { m ->
            markRange(protectedMask, m.range.first, m.range.last + 1)
        }

        // 4. 2文字以上のカタカナ語を保護
        katakanaRunRegex.findAll(text).forEach { m ->
            markRange(protectedMask, m.range.first, m.range.last + 1)
        }

        // 5. 連続スパンを抽出し、漢字を含む非保護スパンのみ再変換対象とする
        val rawSegments = ArrayList<VoiceTextSegment>()
        var i = 0
        while (i < len) {
            val isProtected = protectedMask[i]
            val start = i
            while (i < len && protectedMask[i] == isProtected) {
                i++
            }
            val sub = text.substring(start, i)
            val shouldReconvert = !isProtected && containsKanji(sub)
            rawSegments.add(VoiceTextSegment(text = sub, shouldReconvert = shouldReconvert))
        }

        // 6. 隣接する同一属性の保護セグメントを結合して整理
        val merged = ArrayList<VoiceTextSegment>(rawSegments.size)
        for (seg in rawSegments) {
            val prev = merged.lastOrNull()
            if (prev != null && !prev.shouldReconvert && !seg.shouldReconvert) {
                merged[merged.lastIndex] = VoiceTextSegment(
                    text = prev.text + seg.text,
                    shouldReconvert = false,
                )
            } else {
                merged.add(seg)
            }
        }
        return merged
    }

    /**
     * 再変換結果が元の区間と比べて極端に欠落・膨張していないか検証する。
     */
    fun isSafeReconversionCandidate(original: String, converted: String): Boolean {
        if (converted.isBlank()) return false
        val minLen = (original.length / 2).coerceAtLeast(1)
        val maxLen = original.length * 2 + 2
        return converted.length in minLen..maxLen
    }

    fun containsKanji(text: String): Boolean {
        for (ch in text) {
            if (isKanjiChar(ch)) return true
        }
        return false
    }

    private fun isKanjiChar(ch: Char): Boolean {
        return ch in '\u4E00'..'\u9FFF' || ch in '\u3400'..'\u4DBF' || ch == '々'
    }

    private fun markAllOccurrences(text: String, target: String, mask: BooleanArray) {
        var searchFrom = 0
        val limit = text.length - target.length
        while (searchFrom <= limit) {
            val idx = text.indexOf(target, startIndex = searchFrom)
            if (idx < 0) break
            markRange(mask, idx, idx + target.length)
            searchFrom = idx + 1
        }
    }

    private fun markRange(mask: BooleanArray, start: Int, endExclusive: Int) {
        val s = start.coerceAtLeast(0)
        val e = endExclusive.coerceAtMost(mask.size)
        for (idx in s until e) {
            mask[idx] = true
        }
    }
}
