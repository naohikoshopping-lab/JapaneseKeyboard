package com.kazumaproject.markdownhelperkeyboard.lemino

import android.content.Context
import com.kazumaproject.markdownhelperkeyboard.repository.UserDictionaryRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [LeminoAutoDictionaryRegistrar] と端末ストレージ・Room ユーザー辞書を橋渡しするコーディネーター。
 *
 * - 仮登録状態は `filesDir/lemino/auto_dictionary_state.json` に永続化する。
 * - 2 回一致で昇格した単語は、重複確認のうえで Room のユーザー辞書へ登録する。
 * - 昇格済み一覧は将来の PC（Exner）同期用に JSON / TSV 形式でも書き出す。
 */
@Singleton
class LeminoAutoDictionaryCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val userDictionaryRepository: UserDictionaryRepository,
) {
    private val registrar = LeminoAutoDictionaryRegistrar()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val persistenceMutex = Mutex()
    @Volatile
    private var stateLoaded = false

    private val leminoDir: File
        get() = File(context.filesDir, "lemino").apply { if (!exists()) mkdirs() }

    private val stateFile: File
        get() = File(leminoDir, "auto_dictionary_state.json")

    private val exportJsonFile: File
        get() = File(leminoDir, "auto_dictionary_export.json")

    private val exportTsvFile: File
        get() = File(leminoDir, "auto_dictionary_export.tsv")

    init {
        ioScope.launch { ensureStateLoaded() }
    }

    /** 確定イベントを自動辞書登録エンジンへ渡す。 */
    fun onCommit(
        reading: String,
        surface: String,
        textBeforeCursor: String? = null,
        allowed: Boolean,
    ) {
        if (!allowed) {
            registrar.onCommit(reading, surface, textBeforeCursor, allowed = false)
            return
        }
        ioScope.launch {
            ensureStateLoaded()
            val result = registrar.onCommit(
                reading = reading,
                surface = surface,
                textBeforeCursor = textBeforeCursor,
                nowMs = System.currentTimeMillis(),
                allowed = true,
            )
            handleResult(result)
        }
    }

    /** Backspace 削除イベントを自動辞書登録エンジンへ渡す。 */
    fun onBackspace(
        deleteCount: Int = 1,
        textBeforeCursorAfterDelete: String? = null,
        allowed: Boolean,
    ) {
        if (!allowed) {
            registrar.onBackspace(deleteCount, textBeforeCursorAfterDelete, allowed = false)
            return
        }
        ioScope.launch {
            ensureStateLoaded()
            val result = registrar.onBackspace(
                deleteCount = deleteCount,
                textBeforeCursorAfterDelete = textBeforeCursorAfterDelete,
                nowMs = System.currentTimeMillis(),
                allowed = true,
            )
            handleResult(result)
        }
    }

    /** カーソル移動時に連続組み立てバッファをリセットする。 */
    fun onCursorMoved() {
        registrar.onCursorMoved()
    }

    /** 入力セッション切替時に連続組み立てバッファをリセットする。 */
    fun onSessionReset() {
        registrar.onSessionReset()
    }

    private suspend fun handleResult(result: LeminoAutoDictionaryRegistrar.AutoRegisterResult) {
        when (result) {
            is LeminoAutoDictionaryRegistrar.AutoRegisterResult.Ignored -> Unit
            is LeminoAutoDictionaryRegistrar.AutoRegisterResult.CandidateRecorded -> {
                persistState()
            }
            is LeminoAutoDictionaryRegistrar.AutoRegisterResult.Promoted -> {
                persistState()
                promoteEntry(result.entry)
            }
        }
    }

    private suspend fun promoteEntry(entry: LeminoDictionaryEntry) {
        runCatching {
            val existing = userDictionaryRepository.searchByReadingExactMatchSuspend(entry.reading)
            val alreadyExists = existing.any { it.word == entry.surface }
            if (!alreadyExists) {
                userDictionaryRepository.insert(entry.toUserWord())
                Timber.i(
                    "LeminoAutoDictionary: promoted '%s' -> '%s' (score=%d)",
                    entry.reading,
                    entry.surface,
                    entry.posScore,
                )
            }
            exportPromotedDictionaries()
        }.onFailure { error ->
            Timber.w(error, "LeminoAutoDictionary: failed to promote entry")
        }
    }

    private suspend fun ensureStateLoaded() {
        if (stateLoaded) return
        persistenceMutex.withLock {
            if (stateLoaded) return
            runCatching {
                val file = stateFile
                if (file.isFile) {
                    val root = JSONObject(file.readText(Charsets.UTF_8))
                    val array = root.optJSONArray("pending") ?: JSONArray()
                    val states = ArrayList<LeminoAutoDictionaryRegistrar.PendingCandidateState>(array.length())
                    for (i in 0 until array.length()) {
                        val obj = array.optJSONObject(i) ?: continue
                        states.add(
                            LeminoAutoDictionaryRegistrar.PendingCandidateState(
                                reading = obj.optString("reading"),
                                surface = obj.optString("surface"),
                                count = obj.optInt("count", 0),
                                firstSeenAtMs = obj.optLong("firstSeenAtMs", 0L),
                                lastSeenAtMs = obj.optLong("lastSeenAtMs", 0L),
                                promoted = obj.optBoolean("promoted", false),
                            )
                        )
                    }
                    registrar.restoreState(states)
                }
            }.onFailure { error ->
                Timber.w(error, "LeminoAutoDictionary: failed to load state")
            }
            stateLoaded = true
        }
    }

    private suspend fun persistState() {
        persistenceMutex.withLock {
            runCatching {
                val states = registrar.exportState()
                val array = JSONArray()
                for (state in states) {
                    val obj = JSONObject()
                    obj.put("reading", state.reading)
                    obj.put("surface", state.surface)
                    obj.put("count", state.count)
                    obj.put("firstSeenAtMs", state.firstSeenAtMs)
                    obj.put("lastSeenAtMs", state.lastSeenAtMs)
                    obj.put("promoted", state.promoted)
                    array.put(obj)
                }
                val root = JSONObject().put("version", 1).put("pending", array)
                stateFile.writeText(root.toString(2), Charsets.UTF_8)
            }.onFailure { error ->
                Timber.w(error, "LeminoAutoDictionary: failed to persist state")
            }
        }
    }

    private suspend fun exportPromotedDictionaries() {
        runCatching {
            val promotedEntries = registrar.exportState()
                .filter { it.promoted }
                .map { state ->
                    LeminoDictionaryEntry(
                        reading = state.reading,
                        surface = state.surface,
                        pos = LeminoDictionaryEntry.DEFAULT_POS_NAME,
                        posIndex = LeminoDictionaryEntry.DEFAULT_POS_INDEX,
                        posScore = LeminoDictionaryEntry.DEFAULT_AUTO_SCORE,
                        registeredAt = state.lastSeenAtMs.toString(),
                        source = LeminoDictionaryEntry.SOURCE_AUTO_PROMOTED,
                    )
                }
            exportJsonFile.writeText(
                LeminoDictionaryExchangeCodec.encodeJson(promotedEntries),
                Charsets.UTF_8,
            )
            exportTsvFile.writeText(
                LeminoDictionaryExchangeCodec.encodeTsv(promotedEntries),
                Charsets.UTF_8,
            )
        }.onFailure { error ->
            Timber.w(error, "LeminoAutoDictionary: failed to export promoted dictionaries")
        }
    }
}
