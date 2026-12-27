package com.kazumaproject.markdownhelperkeyboard.lemino

import org.json.JSONArray
import org.json.JSONObject

/**
 * Lemino IME 辞書データの JSON / TSV エンコード・デコードを行うコーデック。
 *
 * R8 難読化時のリフレクション不具合を防ぐため、Gson を使わず Android 標準の org.json のみ使用する。
 * 将来 PC の Exner 辞書と同期しやすいよう、JSON と TSV の双方で往復互換を保つ。
 */
object LeminoDictionaryExchangeCodec {

    const val FORMAT_VERSION = 1

    private const val TSV_HEADER = "# reading\tsurface\tpos\tregisteredAt\tsource"

    // Sumire の PosMapper と対応する品詞インデックス ↔ 日本語品詞名テーブル
    private val INDEX_TO_POS: List<String> = listOf(
        "名詞",     // 0
        "動詞",     // 1
        "形容詞",   // 2
        "副詞",     // 3
        "助動詞",   // 4
        "助詞",     // 5
        "感動詞",   // 6
        "接続詞",   // 7
        "接頭詞",   // 8
        "記号",     // 9
        "連体詞",   // 10
        "その他",   // 11
    )

    private val POS_TO_INDEX: Map<String, Int> = INDEX_TO_POS
        .withIndex()
        .associate { (index, name) -> name to index }

    /** 品詞インデックスを日本語品詞名へ変換する。 */
    fun posNameForIndex(posIndex: Int): String =
        INDEX_TO_POS.getOrNull(posIndex) ?: LeminoDictionaryEntry.DEFAULT_POS_NAME

    /** 日本語品詞名を品詞インデックスへ変換する。 */
    fun posIndexForName(posName: String): Int =
        POS_TO_INDEX[posName.trim()] ?: LeminoDictionaryEntry.DEFAULT_POS_INDEX

    /** Lemino JSON 形式（`{"version":1,"entries":[...]}`）へエンコードする。 */
    fun encodeJson(
        entries: List<LeminoDictionaryEntry>,
        version: Int = FORMAT_VERSION,
    ): String {
        val root = JSONObject()
        root.put("version", version)
        val array = JSONArray()
        for (entry in entries) {
            val obj = JSONObject()
            obj.put("reading", entry.reading)
            obj.put("surface", entry.surface)
            obj.put("pos", entry.pos)
            obj.put("posIndex", entry.posIndex)
            obj.put("posScore", entry.posScore)
            obj.put("registeredAt", entry.registeredAt)
            obj.put("source", entry.source)
            array.put(obj)
        }
        root.put("entries", array)
        return root.toString(2)
    }

    /**
     * JSON テキストから辞書エントリを読み込む。
     * Lemino 形式（`{"version":1,"entries":[...]}`）と Sumire 既存 `UserWord` 配列形式の双方に対応する。
     */
    fun decodeJson(jsonText: String): List<LeminoDictionaryEntry> {
        val trimmed = jsonText.trim().removePrefix("\uFEFF")
        if (trimmed.isEmpty()) return emptyList()

        val array = when {
            trimmed.startsWith("{") -> {
                val root = JSONObject(trimmed)
                root.optJSONArray("entries") ?: JSONArray()
            }

            trimmed.startsWith("[") -> JSONArray(trimmed)
            else -> return emptyList()
        }

        val result = ArrayList<LeminoDictionaryEntry>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val reading = obj.optString("reading").trim()
            val surface = obj.optString("surface").ifBlank { obj.optString("word") }.trim()
            if (reading.isEmpty() || surface.isEmpty()) continue

            val rawPosIndex = if (obj.has("posIndex")) obj.optInt("posIndex", -1) else -1
            val rawPosName = obj.optString("pos").trim()
            val posIndex = when {
                rawPosIndex in INDEX_TO_POS.indices -> rawPosIndex
                rawPosName.isNotEmpty() -> posIndexForName(rawPosName)
                else -> LeminoDictionaryEntry.DEFAULT_POS_INDEX
            }
            val posName = rawPosName.ifEmpty { posNameForIndex(posIndex) }
            val source = obj.optString("source").trim().ifEmpty { LeminoDictionaryEntry.SOURCE_USER }
            val defaultScore = when (source) {
                LeminoDictionaryEntry.SOURCE_PRESET -> LeminoDictionaryEntry.DEFAULT_PRESET_SCORE
                LeminoDictionaryEntry.SOURCE_AUTO_PROMOTED -> LeminoDictionaryEntry.DEFAULT_AUTO_SCORE
                else -> LeminoDictionaryEntry.DEFAULT_USER_SCORE
            }
            val posScore = obj.optInt("posScore", defaultScore)
            val registeredAt = obj.optString("registeredAt").trim()

            result.add(
                LeminoDictionaryEntry(
                    reading = reading,
                    surface = surface,
                    pos = posName,
                    posIndex = posIndex,
                    posScore = posScore,
                    registeredAt = registeredAt,
                    source = source,
                )
            )
        }
        return result
    }

    /** TSV 形式（ヘッダ行付き・最大 5 列）へエンコードする。 */
    fun encodeTsv(entries: List<LeminoDictionaryEntry>): String {
        val sb = StringBuilder()
        sb.append(TSV_HEADER).append('\n')
        for (entry in entries) {
            sb.append(sanitizeTsvField(entry.reading)).append('\t')
                .append(sanitizeTsvField(entry.surface)).append('\t')
                .append(sanitizeTsvField(entry.pos)).append('\t')
                .append(sanitizeTsvField(entry.registeredAt)).append('\t')
                .append(sanitizeTsvField(entry.source)).append('\n')
        }
        return sb.toString()
    }

    /**
     * TSV テキスト（2 列 `reading\tsurface` 〜 5 列）から辞書エントリを読み込む。
     * `#` または `!` で始まるコメント行と空行はスキップする。
     */
    fun decodeTsv(tsvText: String): List<LeminoDictionaryEntry> {
        val cleaned = tsvText.removePrefix("\uFEFF")
        val result = mutableListOf<LeminoDictionaryEntry>()
        for (rawLine in cleaned.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!")) continue
            val cols = rawLine.split('\t')
            if (cols.size < 2) continue

            val reading = cols[0].trim()
            val surface = cols[1].trim()
            if (reading.isEmpty() || surface.isEmpty()) continue

            val posName = cols.getOrNull(2)?.trim().orEmpty().ifEmpty { LeminoDictionaryEntry.DEFAULT_POS_NAME }
            val posIndex = posIndexForName(posName)
            val registeredAt = cols.getOrNull(3)?.trim().orEmpty()
            val source = cols.getOrNull(4)?.trim().orEmpty().ifEmpty { LeminoDictionaryEntry.SOURCE_USER }
            val posScore = when (source) {
                LeminoDictionaryEntry.SOURCE_PRESET -> LeminoDictionaryEntry.DEFAULT_PRESET_SCORE
                LeminoDictionaryEntry.SOURCE_AUTO_PROMOTED -> LeminoDictionaryEntry.DEFAULT_AUTO_SCORE
                else -> LeminoDictionaryEntry.DEFAULT_USER_SCORE
            }

            result.add(
                LeminoDictionaryEntry(
                    reading = reading,
                    surface = surface,
                    pos = posName,
                    posIndex = posIndex,
                    posScore = posScore,
                    registeredAt = registeredAt,
                    source = source,
                )
            )
        }
        return result
    }

    /** テキスト先頭から JSON / TSV を自動判別してデコードする。 */
    fun decodeAuto(text: String): List<LeminoDictionaryEntry> {
        val trimmed = text.trim().removePrefix("\uFEFF")
        if (trimmed.isEmpty()) return emptyList()
        return if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            decodeJson(trimmed)
        } else {
            decodeTsv(trimmed)
        }
    }

    /** preset_vocabulary.json の version 番号を取得する。 */
    fun readVersion(jsonText: String): Int {
        val trimmed = jsonText.trim().removePrefix("\uFEFF")
        if (!trimmed.startsWith("{")) return 0
        return JSONObject(trimmed).optInt("version", 0)
    }

    private fun sanitizeTsvField(value: String): String =
        value.replace("\t", " ").replace("\r", " ").replace("\n", " ")
}
