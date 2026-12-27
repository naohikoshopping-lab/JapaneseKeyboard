package com.kazumaproject.markdownhelperkeyboard.lemino

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Exner 風の自動辞書登録を検出する純粋 Kotlin ステートマシン（Android 依存なし）。
 *
 * 以下の 2 パターンを検出し、同じ組み立てが [PROMOTION_THRESHOLD] 回（2 回）起きたときに本登録候補として昇格させる。
 * 1. 分割確定の自動結合: 例「ごうせい」→「剛性」確定＋「りつ」→「率」確定 ⇒ `ごうせいりつ → 剛性率`
 * 2. 不要文字を消して組み立てるパターン:
 *    例「さいど」→「再度」確定 → Backspace「度」→「こうせい」→「校正」確定 → Backspace「正」 ⇒ `さいこう → 再校`
 */
class LeminoAutoDictionaryRegistrar(
    private val promotionThreshold: Int = PROMOTION_THRESHOLD,
    private val maxBufferSize: Int = MAX_BUFFER_SIZE,
    private val sessionWindowMs: Long = SESSION_WINDOW_MS,
) {
    /** 確定イベントのリングバッファ要素。 */
    data class CommitSegment(
        val reading: String,
        val surface: String,
        val timestampMs: Long,
        val trimmedByBackspace: Boolean = false,
    )

    /** 仮登録候補の追跡状態。 */
    data class PendingCandidateState(
        val reading: String,
        val surface: String,
        val count: Int,
        val firstSeenAtMs: Long,
        val lastSeenAtMs: Long,
        val promoted: Boolean,
    )

    /** 自動辞書登録イベントの判定結果。 */
    sealed class AutoRegisterResult {
        data object Ignored : AutoRegisterResult()
        data class CandidateRecorded(val reading: String, val surface: String, val count: Int) : AutoRegisterResult()
        data class Promoted(val entry: LeminoDictionaryEntry) : AutoRegisterResult()
    }

    private val lock = Any()
    private val buffer = ArrayDeque<CommitSegment>()
    private val pendingStates = LinkedHashMap<Pair<String, String>, PendingCandidateState>()
    private var lastEventTimestampMs: Long = 0L

    /** 確定イベントを記録し、分割確定の結合パターンを評価する。 */
    fun onCommit(
        reading: String,
        surface: String,
        textBeforeCursor: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        allowed: Boolean = true,
    ): AutoRegisterResult = synchronized(lock) {
        if (!allowed) {
            clearBufferInternal()
            return AutoRegisterResult.Ignored
        }
        val cleanReading = reading.trim()
        val cleanSurface = surface.trim()
        if (cleanReading.isEmpty() || cleanSurface.isEmpty()) {
            return AutoRegisterResult.Ignored
        }

        expireBufferIfStale(nowMs)
        buffer.addLast(
            CommitSegment(
                reading = cleanReading,
                surface = cleanSurface,
                timestampMs = nowMs,
                trimmedByBackspace = false,
            )
        )
        while (buffer.size > maxBufferSize) {
            buffer.removeFirst()
        }
        lastEventTimestampMs = nowMs

        // パターン1: 分割確定の自動結合（直近2セグメント、続けて直近3セグメントも確認）
        val list = buffer.toList()
        var bestResult: AutoRegisterResult = AutoRegisterResult.Ignored

        for (span in 2..3) {
            if (list.size < span) continue
            val window = list.subList(list.size - span, list.size)
            val combinedReading = window.joinToString("") { it.reading }
            val combinedSurface = window.joinToString("") { it.surface }

            // 3セグメント結合は短すぎる場合に誤爆しやすいため、直前セグメントも未削除で自然な長さの時のみ
            if (span == 3 && (combinedReading.length > MAX_TERM_LENGTH || combinedSurface.length > MAX_TERM_LENGTH)) {
                continue
            }
            if (textBeforeCursor != null && !textBeforeCursor.endsWith(combinedSurface)) {
                continue
            }
            if (!isEligiblePair(combinedReading, combinedSurface, window)) {
                continue
            }
            val result = recordCandidateInternal(combinedReading, combinedSurface, nowMs)
            if (result is AutoRegisterResult.Promoted) {
                return result
            }
            if (result is AutoRegisterResult.CandidateRecorded && bestResult is AutoRegisterResult.Ignored) {
                bestResult = result
            }
        }
        return bestResult
    }

    /** Backspace 削除イベントを記録し、不要文字削除後の組み立てパターンを評価する。 */
    fun onBackspace(
        deleteCount: Int = 1,
        textBeforeCursorAfterDelete: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        allowed: Boolean = true,
    ): AutoRegisterResult = synchronized(lock) {
        if (!allowed) {
            clearBufferInternal()
            return AutoRegisterResult.Ignored
        }
        if (deleteCount <= 0 || buffer.isEmpty()) {
            return AutoRegisterResult.Ignored
        }
        expireBufferIfStale(nowMs)
        if (buffer.isEmpty()) {
            return AutoRegisterResult.Ignored
        }
        lastEventTimestampMs = nowMs

        var remainingDeletes = deleteCount
        while (remainingDeletes > 0 && buffer.isNotEmpty()) {
            val tail = buffer.removeLast()
            val codePointCount = tail.surface.codePointCount(0, tail.surface.length)
            if (remainingDeletes >= codePointCount) {
                remainingDeletes -= codePointCount
                continue
            }
            val keepCodePoints = codePointCount - remainingDeletes
            val endIndex = tail.surface.offsetByCodePoints(0, keepCodePoints)
            val remainingSurface = tail.surface.substring(0, endIndex)
            remainingDeletes = 0

            val shortenedReading = estimatePrefixReadingAfterSuffixTrim(
                reading = tail.reading,
                originalSurface = tail.surface,
                remainingSurface = remainingSurface,
            ) ?: run {
                // 読みの対応が安全に推定できない場合は誤学習防止のためバッファをリセット
                clearBufferInternal()
                return AutoRegisterResult.Ignored
            }

            buffer.addLast(
                CommitSegment(
                    reading = shortenedReading,
                    surface = remainingSurface,
                    timestampMs = nowMs,
                    trimmedByBackspace = true,
                )
            )
        }

        // パターン2: バッファ内に Backspace で削ったセグメントが含まれる場合、末尾2セグメントの結合を評価
        if (buffer.size < 2) return AutoRegisterResult.Ignored
        val list = buffer.toList()
        val window = list.subList(list.size - 2, list.size)
        if (window.none { it.trimmedByBackspace }) {
            return AutoRegisterResult.Ignored
        }

        val combinedReading = window.joinToString("") { it.reading }
        val combinedSurface = window.joinToString("") { it.surface }
        if (textBeforeCursorAfterDelete != null && !textBeforeCursorAfterDelete.endsWith(combinedSurface)) {
            return AutoRegisterResult.Ignored
        }
        if (!isEligiblePair(combinedReading, combinedSurface, window)) {
            return AutoRegisterResult.Ignored
        }
        return recordCandidateInternal(combinedReading, combinedSurface, nowMs)
    }

    /** カーソル移動時は編集コンテキストが切れたとみなし、リングバッファのみクリアする。 */
    fun onCursorMoved() = synchronized(lock) {
        clearBufferInternal()
    }

    /** 入力セッション開始・切り替え時にリングバッファのみクリアする（仮登録カウントは維持）。 */
    fun onSessionReset() = synchronized(lock) {
        clearBufferInternal()
    }

    /** 永続化用に現在の仮登録状態マップをコピー出力する。 */
    fun exportState(): List<PendingCandidateState> = synchronized(lock) {
        pendingStates.values.toList()
    }

    /** 永続化ファイルから仮登録状態を復元する。 */
    fun restoreState(states: List<PendingCandidateState>) = synchronized(lock) {
        pendingStates.clear()
        for (state in states) {
            if (state.reading.isNotEmpty() && state.surface.isNotEmpty()) {
                pendingStates[state.reading to state.surface] = state
            }
        }
    }

    private fun clearBufferInternal() {
        buffer.clear()
        lastEventTimestampMs = 0L
    }

    private fun expireBufferIfStale(nowMs: Long) {
        if (lastEventTimestampMs > 0L && nowMs - lastEventTimestampMs > sessionWindowMs) {
            buffer.clear()
        }
    }

    private fun recordCandidateInternal(
        reading: String,
        surface: String,
        nowMs: Long,
    ): AutoRegisterResult {
        val key = reading to surface
        val existing = pendingStates[key]
        if (existing?.promoted == true) {
            return AutoRegisterResult.Ignored
        }

        val newCount = (existing?.count ?: 0) + 1
        val shouldPromote = newCount >= promotionThreshold
        val updated = PendingCandidateState(
            reading = reading,
            surface = surface,
            count = newCount,
            firstSeenAtMs = existing?.firstSeenAtMs ?: nowMs,
            lastSeenAtMs = nowMs,
            promoted = shouldPromote,
        )
        pendingStates[key] = updated

        return if (shouldPromote) {
            val entry = LeminoDictionaryEntry(
                reading = reading,
                surface = surface,
                pos = LeminoDictionaryEntry.DEFAULT_POS_NAME,
                posIndex = LeminoDictionaryEntry.DEFAULT_POS_INDEX,
                posScore = LeminoDictionaryEntry.DEFAULT_AUTO_SCORE,
                registeredAt = formatIsoTimestamp(nowMs),
                source = LeminoDictionaryEntry.SOURCE_AUTO_PROMOTED,
            )
            AutoRegisterResult.Promoted(entry)
        } else {
            AutoRegisterResult.CandidateRecorded(reading, surface, newCount)
        }
    }

    companion object {
        const val PROMOTION_THRESHOLD = 2
        const val MAX_BUFFER_SIZE = 16
        const val SESSION_WINDOW_MS = 15_000L
        const val MIN_TERM_LENGTH = 2
        const val MAX_TERM_LENGTH = 16

        private val HIRAGANA_ONLY_REGEX = Regex("^[\\u3041-\\u3096\\u30FC]+$")
        private val KANA_ONLY_REGEX = Regex("^[\\u3041-\\u3096\\u30A1-\\u30F6\\u30FC]+$")
        private val DIGIT_ONLY_REGEX = Regex("^[0-9０-９]+$")
        private val SMALL_KANA = setOf('ゃ', 'ゅ', 'ょ', 'ぁ', 'ぃ', 'ぅ', 'ぇ', 'ぉ', 'ゎ', 'ャ', 'ュ', 'ョ', 'ァ', 'ィ', 'ゥ', 'ェ', 'ォ')
        private val MORAE_EXTENDERS = setOf('い', 'う', 'ん', 'っ', 'ー')

        // 誤結合を防ぐための代表的な助詞一覧
        private val PARTICLE_SURFACES = setOf(
            "は", "が", "を", "に", "へ", "と", "で", "や", "の", "も",
            "か", "ね", "よ", "わ", "ぞ", "ぜ", "さ",
            "から", "まで", "より", "ほど", "だけ", "しか", "ばかり",
            "など", "くらい", "ぐらい", "こそ", "さえ", "でも",
        )

        /** 誤学習防止ガードを通過するペアか判定する。 */
        fun isEligiblePair(
            reading: String,
            surface: String,
            segments: List<CommitSegment>,
        ): Boolean {
            if (reading.length !in MIN_TERM_LENGTH..MAX_TERM_LENGTH) return false
            if (surface.length !in MIN_TERM_LENGTH..MAX_TERM_LENGTH) return false
            if (!HIRAGANA_ONLY_REGEX.matches(reading)) return false
            if (DIGIT_ONLY_REGEX.matches(surface)) return false
            if (reading == surface) return false
            if (HIRAGANA_ONLY_REGEX.matches(surface)) return false
            if (surface.any { it.isWhitespace() || isDisallowedSymbol(it) }) return false
            if (surface in PARTICLE_SURFACES) return false
            if (segments.firstOrNull()?.surface in PARTICLE_SURFACES) return false
            if (segments.lastOrNull()?.surface in PARTICLE_SURFACES) return false
            if (segments.all { it.surface == segments.first().surface }) return false
            return true
        }

        /**
         * 表記末尾から不要文字が削除されたときの、残った表記に対応する先頭読みを推定する。
         * 安全に推定できない場合は null を返す。
         */
        fun estimatePrefixReadingAfterSuffixTrim(
            reading: String,
            originalSurface: String,
            remainingSurface: String,
        ): String? {
            if (reading.isEmpty() || remainingSurface.isEmpty()) return null
            if (!originalSurface.startsWith(remainingSurface)) return null

            val removedSuffix = originalSurface.substring(remainingSurface.length)
            if (removedSuffix.isEmpty()) return reading

            // ケース1: 削除した末尾がすべてひらがな／カタカナなら読み末尾から厳密一致で削る
            if (KANA_ONLY_REGEX.matches(removedSuffix)) {
                val removedHira = katakanaToHiragana(removedSuffix)
                if (reading.endsWith(removedHira) && reading.length > removedHira.length) {
                    val trimmed = reading.removeSuffix(removedHira)
                    return trimmed.takeIf { HIRAGANA_ONLY_REGEX.matches(it) }
                }
            }

            // ケース2: 2文字漢字熟語から末尾1文字を削って先頭1文字を残した場合の音読み推定
            if (originalSurface.length == 2 &&
                remainingSurface.length == 1 &&
                isKanji(originalSurface[0]) &&
                isKanji(originalSurface[1])
            ) {
                val estimated = estimateFirstKanjiReading(reading)
                if (estimated != null && HIRAGANA_ONLY_REGEX.matches(estimated)) {
                    return estimated
                }
            }

            // ケース3: 残り文字列自体がすべてかなの場合はそのまま読みとして採用
            if (KANA_ONLY_REGEX.matches(remainingSurface)) {
                val remHira = katakanaToHiragana(remainingSurface)
                if (reading.startsWith(remHira)) return remHira
            }

            return null
        }

        private fun estimateFirstKanjiReading(reading: String): String? {
            val units = splitJapaneseUnits(reading)
            if (units.size < 2) return null

            return when (units.size) {
                2 -> units[0]
                3 -> {
                    // 例: さいど (さ・い・ど) → さい + ど
                    // 2文字目が二重母音・撥音・促音・長音なら先頭2単位を1文字目と推定
                    if (units[1].length == 1 && units[1][0] in MORAE_EXTENDERS) {
                        units[0] + units[1]
                    } else {
                        units[0]
                    }
                }
                4 -> {
                    // 例: こうせい (こ・う・せ・い) → こう + せい
                    units[0] + units[1]
                }
                else -> {
                    // 拗音等で5モーラ以上の熟語（例: ちゅうとう → ちゅ・う・と・う）
                    if (units[1].length == 1 && units[1][0] in MORAE_EXTENDERS) {
                        units[0] + units[1]
                    } else {
                        units[0]
                    }
                }
            }
        }

        /** 拗音（ゃゅょ等）を直前の文字に結合したモーラ単位へ分割する。 */
        private fun splitJapaneseUnits(text: String): List<String> {
            val units = mutableListOf<String>()
            for (ch in text) {
                if (ch in SMALL_KANA && units.isNotEmpty()) {
                    units[units.lastIndex] = units.last() + ch
                } else {
                    units.add(ch.toString())
                }
            }
            return units
        }

        private fun katakanaToHiragana(text: String): String = buildString(text.length) {
            for (ch in text) {
                append(if (ch in '\u30A1'..'\u30F6') (ch.code - 0x60).toChar() else ch)
            }
        }

        private fun isKanji(ch: Char): Boolean {
            val block = Character.UnicodeBlock.of(ch)
            return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
                block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
                block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS
        }

        private fun isDisallowedSymbol(ch: Char): Boolean {
            val type = Character.getType(ch)
            return type == Character.OTHER_PUNCTUATION.toInt() ||
                type == Character.START_PUNCTUATION.toInt() ||
                type == Character.END_PUNCTUATION.toInt() ||
                type == Character.CONNECTOR_PUNCTUATION.toInt() ||
                type == Character.DASH_PUNCTUATION.toInt() && ch != 'ー' ||
                type == Character.MATH_SYMBOL.toInt() ||
                type == Character.CURRENCY_SYMBOL.toInt() ||
                type == Character.OTHER_SYMBOL.toInt() ||
                ch.isISOControl()
        }

        private fun formatIsoTimestamp(epochMs: Long): String {
            val formatter = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            formatter.timeZone = TimeZone.getTimeZone("UTC")
            return formatter.format(Date(epochMs))
        }
    }
}
