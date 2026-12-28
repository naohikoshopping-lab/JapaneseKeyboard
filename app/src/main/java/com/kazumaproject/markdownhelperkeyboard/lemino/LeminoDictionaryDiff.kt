package com.kazumaproject.markdownhelperkeyboard.lemino

import com.kazumaproject.markdownhelperkeyboard.user_dictionary.database.UserWord

/**
 * 他 IME や別デバイスから読み込んだ辞書と既存ユーザー辞書の差分を計算する純粋ロジック。
 *
 * (reading, word) の組で重複を判定し、未登録の新規エントリのみを抽出する。
 */
object LeminoDictionaryDiff {

    data class DiffResult(
        val newWords: List<UserWord>,
        val duplicateCount: Int,
        val totalCandidateCount: Int,
    ) {
        val newCount: Int get() = newWords.size
    }

    /**
     * 既存辞書 [existing] と読み込み候補 [candidates] を比較し、未登録分のみ返す。
     * 候補リスト内での重複も同時に除外し、duplicateCount へ合算する。
     */
    fun compute(
        existing: List<UserWord>,
        candidates: List<UserWord>,
    ): DiffResult {
        val seenKeys = HashSet<Pair<String, String>>(existing.size + candidates.size)
        for (word in existing) {
            seenKeys.add(keyOf(word))
        }

        val newWords = mutableListOf<UserWord>()
        var duplicateCount = 0

        for (candidate in candidates) {
            val reading = candidate.reading.trim()
            val surface = candidate.word.trim()
            if (reading.isEmpty() || surface.isEmpty()) continue

            val key = reading to surface
            if (seenKeys.add(key)) {
                newWords.add(
                    candidate.copy(
                        id = 0,
                        reading = reading,
                        word = surface,
                    )
                )
            } else {
                duplicateCount++
            }
        }

        return DiffResult(
            newWords = newWords,
            duplicateCount = duplicateCount,
            totalCandidateCount = newWords.size + duplicateCount,
        )
    }

    /**
     * インポート確認ダイアログに表示するメッセージを生成する。
     */
    fun formatPreviewMessage(
        diff: DiffResult,
        maxSamples: Int = 5,
    ): String {
        val sb = StringBuilder()
        sb.append("新規追加: ").append(diff.newCount).append(" 件\n")
        sb.append("重複スキップ: ").append(diff.duplicateCount).append(" 件")

        if (diff.newWords.isNotEmpty() && maxSamples > 0) {
            sb.append("\n\n追加される単語（先頭")
                .append(diff.newWords.size.coerceAtMost(maxSamples))
                .append("件）:")
            for (word in diff.newWords.take(maxSamples)) {
                sb.append("\n・").append(word.word).append("（").append(word.reading).append("）")
            }
            if (diff.newWords.size > maxSamples) {
                sb.append("\n…ほか ").append(diff.newWords.size - maxSamples).append(" 件")
            }
        }
        return sb.toString()
    }

    private fun keyOf(word: UserWord): Pair<String, String> =
        word.reading.trim() to word.word.trim()
}
