package com.kazumaproject.markdownhelperkeyboard.lemino

import android.content.Context
import com.kazumaproject.markdownhelperkeyboard.repository.UserDictionaryRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * APK 同梱のプリセット辞書（assets/lemino/preset_vocabulary.json）をユーザー辞書へ自動投入するシーダー。
 *
 * - SharedPreferences に保存したバージョン番号より assets 側の version が大きい場合のみ投入する。
 * - UserWordDao.insertAll は OnConflictStrategy.IGNORE のため、既存の手動登録語は上書きしない。
 */
@Singleton
class LeminoPresetDictionarySeeder @Inject constructor(
    @ApplicationContext private val context: Context,
    private val userDictionaryRepository: UserDictionaryRepository,
) {
    private val seedMutex = Mutex()

    suspend fun seedIfNeeded() = withContext(Dispatchers.IO) {
        seedMutex.withLock {
            runCatching {
                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val appliedVersion = prefs.getInt(KEY_PRESET_DICT_VERSION, 0)

                val jsonText = context.assets.open(PRESET_ASSET_PATH).use { input ->
                    input.bufferedReader(Charsets.UTF_8).readText()
                }
                val assetVersion = LeminoDictionaryExchangeCodec.readVersion(jsonText)
                if (assetVersion <= 0 || assetVersion <= appliedVersion) {
                    return@runCatching
                }

                val entries = LeminoDictionaryExchangeCodec.decodeJson(jsonText)
                if (entries.isNotEmpty()) {
                    userDictionaryRepository.insertAll(entries.map { it.toUserWord() })
                }

                prefs.edit().putInt(KEY_PRESET_DICT_VERSION, assetVersion).apply()
                Timber.i(
                    "LeminoPresetDictionarySeeder: seeded %d preset words (version %d -> %d)",
                    entries.size,
                    appliedVersion,
                    assetVersion,
                )
            }.onFailure { error ->
                Timber.w(error, "LeminoPresetDictionarySeeder: failed to seed preset vocabulary")
            }
        }
    }

    companion object {
        const val PREFS_NAME = "lemino_ime_prefs"
        const val KEY_PRESET_DICT_VERSION = "lemino_preset_dict_version"
        const val PRESET_ASSET_PATH = "lemino/preset_vocabulary.json"
    }
}
