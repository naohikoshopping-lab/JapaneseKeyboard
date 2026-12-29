package com.kazumaproject.markdownhelperkeyboard.lemino

import com.kazumaproject.markdownhelperkeyboard.converter.engine.KanaKanjiEngine
import com.kazumaproject.markdownhelperkeyboard.converter.path_algorithm.ChunkLattice
import com.kazumaproject.markdownhelperkeyboard.dictionary_override.DictionaryCategory
import com.kazumaproject.markdownhelperkeyboard.joint_ime.BunsetsuNazunaBeamDecoder
import com.kazumaproject.markdownhelperkeyboard.joint_ime.CandidateReranker
import com.kazumaproject.markdownhelperkeyboard.joint_ime.JointCandidateFusion
import com.kazumaproject.markdownhelperkeyboard.joint_ime.JointCandidatePoolBuilder
import com.kazumaproject.markdownhelperkeyboard.repository.LearnRepository
import com.kazumaproject.markdownhelperkeyboard.repository.UserDictionaryRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * VoiceBubble（Kirinki オフライン）から受け取ったテキストを、
 * Lemino 内部の辞書・読み戻し（JapaneseReadingEstimator）・文脈AI（nazuna）で
 * オフラインのまま再変換するパイプライン。
 */
class LeminoVoiceKanjiReconverter(
    private val engineProvider: suspend () -> KanaKanjiEngine?,
    private val userDictionaryRepositoryProvider: () -> UserDictionaryRepository?,
    private val learnRepositoryProvider: () -> LearnRepository?,
    private val enabledCategoriesProvider: () -> Set<DictionaryCategory>,
    private val candidateRerankerProvider: () -> CandidateReranker?,
    private val isNazunaEnabledProvider: () -> Boolean,
    private val conversionDispatcher: CoroutineDispatcher,
) {
    suspend fun reconvert(
        rawText: String,
        leftContextFromEditor: String = "",
    ): String {
        if (rawText.isBlank()) return rawText

        val normalized = LeminoVoiceTextSegments.normalizeBeforeSplit(rawText)
        val result = withTimeoutOrNull(TOTAL_TIMEOUT_MS) {
            try {
                reconvertInternal(normalized, leftContextFromEditor)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                normalized
            }
        }
        return result ?: normalized
    }

    private suspend fun reconvertInternal(
        normalizedText: String,
        leftContextFromEditor: String,
    ): String {
        val engine = engineProvider() ?: return normalizedText
        val userDict = userDictionaryRepositoryProvider() ?: return normalizedText

        val protectedTerms = runCatching {
            userDict.getSurfaceToReadingsMap().keys
        }.getOrDefault(emptySet())

        val segments = LeminoVoiceTextSegments.splitForReconversion(
            rawText = normalizedText,
            protectedTerms = protectedTerms,
        )
        if (segments.none { it.shouldReconvert }) {
            return normalizedText
        }

        val reranker = candidateRerankerProvider()
        val useNazuna = isNazunaEnabledProvider() && reranker?.isReady == true
        val categories = enabledCategoriesProvider()
        val learnRepo = learnRepositoryProvider()

        val rebuilt = StringBuilder(normalizedText.length + 16)
        for (idx in segments.indices) {
            val seg = segments[idx]
            if (!seg.shouldReconvert) {
                rebuilt.append(seg.text)
                continue
            }

            val leftContext = (leftContextFromEditor + rebuilt.toString()).takeLast(LEFT_CONTEXT_CHARS)
            val rightContext = segments.drop(idx + 1).joinToString("") { it.text }.take(RIGHT_CONTEXT_CHARS)

            val converted = reconvertSingleSegment(
                segmentText = seg.text,
                leftContext = leftContext,
                rightContext = rightContext,
                engine = engine,
                userDict = userDict,
                learnRepo = learnRepo,
                categories = categories,
                reranker = reranker,
                useNazuna = useNazuna,
            )

            if (LeminoVoiceTextSegments.isSafeReconversionCandidate(seg.text, converted)) {
                rebuilt.append(converted)
            } else {
                rebuilt.append(seg.text)
            }
        }

        return rebuilt.toString()
    }

    private suspend fun reconvertSingleSegment(
        segmentText: String,
        leftContext: String,
        rightContext: String,
        engine: KanaKanjiEngine,
        userDict: UserDictionaryRepository,
        learnRepo: LearnRepository?,
        categories: Set<DictionaryCategory>,
        reranker: CandidateReranker?,
        useNazuna: Boolean,
    ): String {
        // 1. 読み戻し（漢字混じり → ひらがな読み）
        val estimated = withContext(conversionDispatcher) {
            runCatching { engine.estimateReadingFromSurface(segmentText, userDict) }.getOrNull()
        } ?: return segmentText

        val reading = estimated.reading.trim()
        if (estimated.hadUnknownKanji || reading.isEmpty() || LeminoVoiceTextSegments.containsKanji(reading)) {
            return segmentText
        }

        // 2. 文節変換候補 ＋ ChunkLattice 生成
        var chunkLattice: ChunkLattice? = null
        val bunsetsuResult = withContext(conversionDispatcher) {
            runCatching {
                engine.getCandidatesWithoutPredictionWithBunsetsu(
                    input = reading,
                    n = MAX_CANDIDATES,
                    enabledDictionaryCategories = categories,
                    userDictionaryRepository = userDict,
                    learnRepository = learnRepo,
                    typoCorrectionOffsetScore = DEFAULT_TYPO_OFFSET_SCORE,
                    omissionSearchOffsetScore = DEFAULT_OMISSION_OFFSET_SCORE,
                    beamWidth = DEFAULT_BEAM_WIDTH,
                    chunkLatticeCollector = { lattice -> chunkLattice = lattice },
                )
            }.getOrNull()
        } ?: return segmentText

        if (bunsetsuResult.candidates.isEmpty()) {
            return segmentText
        }

        // 3. nazuna AI 文脈リランキング（有効かつロード済みの場合）
        if (useNazuna && reranker != null) {
            val lattice = chunkLattice
            val beamResult = if (lattice != null) {
                runCatching {
                    reranker.decodeChunkLatticeWithScores(
                        leftContext = leftContext,
                        rightContext = rightContext,
                        rawInput = reading,
                        style = RERANKER_STYLE,
                        chunkLattice = lattice,
                    )
                }.getOrDefault(BunsetsuNazunaBeamDecoder.BeamDecodeResult(emptyList(), 0.0, false))
            } else {
                BunsetsuNazunaBeamDecoder.BeamDecodeResult(emptyList(), 0.0, false)
            }

            val pool = JointCandidatePoolBuilder.buildPool(
                rawInput = reading,
                layerACandidates = bunsetsuResult.candidates,
                layerBVerified = emptyList(),
                maxPoolSize = MAX_CANDIDATES,
                beamCandidates = beamResult.candidates,
                hasExternalContext = JointCandidateFusion.hasEffectiveExternalContext(leftContext, rightContext),
            )

            val reranked = if (pool.size > 1) {
                runCatching {
                    reranker.rerankWithPrecomputedScores(
                        leftContext = leftContext,
                        rightContext = rightContext,
                        rawInput = reading,
                        style = RERANKER_STYLE,
                        candidates = pool,
                        precomputedLmScores = beamResult.finalStepLmScores,
                    )
                }.getOrNull()
            } else {
                null
            }

            val bestNazuna = reranked?.firstOrNull()?.string
                ?: beamResult.candidates.firstOrNull()?.string
                ?: bunsetsuResult.candidates.firstOrNull()?.string
            if (!bestNazuna.isNullOrBlank()) {
                return bestNazuna
            }
        }

        return bunsetsuResult.candidates.firstOrNull()?.string ?: segmentText
    }

    companion object {
        private const val TOTAL_TIMEOUT_MS = 1_800L
        private const val LEFT_CONTEXT_CHARS = 32
        private const val RIGHT_CONTEXT_CHARS = 24
        private const val MAX_CANDIDATES = 12
        private const val DEFAULT_BEAM_WIDTH = 20
        private const val DEFAULT_TYPO_OFFSET_SCORE = 1000
        private const val DEFAULT_OMISSION_OFFSET_SCORE = 1000
        private const val RERANKER_STYLE = "standard"
    }
}
