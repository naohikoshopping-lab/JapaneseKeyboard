package com.kazumaproject.markdownhelperkeyboard.lemino

import com.kazumaproject.markdownhelperkeyboard.user_dictionary.database.UserWord

/**
 * Lemino IME 独自の辞書エントリ表現（プリセット辞書・自動登録辞書・JSON/TSV 入出力で共通利用）。
 *
 * 将来 PC の Exner 辞書と同期しやすいよう、読み・表記・品詞・登録日時・ソースを保持する。
 */
data class LeminoDictionaryEntry(
    val reading: String,
    val surface: String,
    val pos: String = DEFAULT_POS_NAME,
    val posIndex: Int = DEFAULT_POS_INDEX,
    val posScore: Int = DEFAULT_PRESET_SCORE,
    val registeredAt: String = "",
    val source: String = SOURCE_USER,
) {
    /** Sumire 本体のユーザー辞書エンティティへ変換する。 */
    fun toUserWord(): UserWord = UserWord(
        id = 0,
        word = surface,
        reading = reading,
        posIndex = posIndex,
        posScore = posScore,
    )

    companion object {
        const val DEFAULT_POS_NAME = "名詞"
        const val DEFAULT_POS_INDEX = 0

        /** プリセット辞書（建築用語等）の優先コスト。標準ユーザー辞書（4000）より優先させる。 */
        const val DEFAULT_PRESET_SCORE = 1000

        /** Exner 風の自動辞書登録（2回一致昇格）の優先コスト。 */
        const val DEFAULT_AUTO_SCORE = 1500

        /** 手動登録エントリの標準コスト。 */
        const val DEFAULT_USER_SCORE = 4000

        const val SOURCE_PRESET = "preset"
        const val SOURCE_AUTO_PROMOTED = "auto_promoted"
        const val SOURCE_USER = "user"
    }
}
