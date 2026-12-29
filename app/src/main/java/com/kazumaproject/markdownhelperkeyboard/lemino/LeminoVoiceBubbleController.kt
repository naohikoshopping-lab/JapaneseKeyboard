package com.kazumaproject.markdownhelperkeyboard.lemino

import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputConnection
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * キーボード上部バー右上に配置する VoiceBubble 連携バー（↩ 戻す / 🎤 / ✨）を管理する。
 *
 * - INTERNET 権限ゼロを維持し、明示的 Intent と request_id 検証で安全に連携する。
 * - 文書校正・敬語化で直接置き換えた直後は、ワンタップで元の文章へ戻す（Undo）ボタンを表示する。
 */
class LeminoVoiceBubbleController(
    private val context: Context,
    private val inputConnectionProvider: () -> InputConnection?,
    private val coroutineScope: CoroutineScope? = null,
    private val kirinkiReconverter: (suspend (rawText: String, leftContext: String) -> String)? = null,
    private val enableKirinkiAutoReconvert: Boolean = false,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var receiverRegistered = false
    private var undoButtonView: TextView? = null
    private var pastePendingButtonView: TextView? = null
    private var voiceBubbleIconView: LeminoVoiceBubbleIconView? = null
    private var currentVoiceState = LeminoVoiceBubbleIconView.VisualState.IDLE

    private var pendingVoiceRequestId: String? = null
    private var pendingRewriteRequestId: String? = null
    private var pendingRewriteTarget: LeminoVoiceBubbleContract.RewriteTarget? = null
    private var activeUndoSnapshot: LeminoVoiceBubbleContract.UndoSnapshot? = null
    private var pendingInsert: LeminoVoiceBubbleContract.PendingInsert? = null

    private val clearUndoRunnable = Runnable {
        clearUndoState()
    }

    private val clearPendingInsertRunnable = Runnable {
        clearPendingInsert()
    }

    private val autoCommitPendingRunnable = Runnable {
        tryCommitPendingInsert(fromAutoResume = true)
    }

    private val resetVoiceStateRunnable = Runnable {
        updateVoiceIconState(LeminoVoiceBubbleIconView.VisualState.IDLE, 0, 0)
    }

    private var pendingStopFallbackIntent: Intent? = null
    private val stopFallbackRunnable = Runnable {
        val fallbackIntent = pendingStopFallbackIntent ?: return@Runnable
        pendingStopFallbackIntent = null
        if (currentVoiceState == LeminoVoiceBubbleIconView.VisualState.RECORDING) {
            startBridgeActivity(fallbackIntent)
        }
    }

    private val resultReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != LeminoVoiceBubbleContract.REPLY_ACTION) return
            mainHandler.post { handleVoiceBubbleResult(intent) }
        }
    }

    fun attach(container: ViewGroup) {
        registerReceiverIfNeeded()
        if (container.tag == TAG_ATTACHED) {
            updateUndoButtonVisibility()
            return
        }
        container.removeAllViews()
        container.tag = TAG_ATTACHED

        val pasteBtn = createChipButton(
            label = "📋 貼り付け",
            bgColor = Color.parseColor("#DBEAFE"),
            textColor = Color.parseColor("#1E40AF"),
            contentDesc = "未反映の音声入力結果を貼り付ける",
        ).apply {
            visibility = View.GONE
            setOnClickListener { tryCommitPendingInsert(fromAutoResume = false) }
        }
        pastePendingButtonView = pasteBtn

        val undoBtn = createChipButton(
            label = "↩ 戻す",
            bgColor = Color.parseColor("#FEF3C7"),
            textColor = Color.parseColor("#92400E"),
            contentDesc = "VoiceBubbleの置き換えを元に戻す",
        ).apply {
            visibility = View.GONE
            setOnClickListener { performUndo() }
        }
        undoButtonView = undoBtn

        val micBtn = LeminoVoiceBubbleIconView(context).apply {
            contentDescription = "VoiceBubble 音声入力"
            isClickable = true
            isFocusable = true
            updateState(currentVoiceState)
            setOnClickListener { launchVoiceInput() }
        }
        voiceBubbleIconView = micBtn

        val rewriteBtn = createChipButton(
            label = "✨",
            bgColor = Color.TRANSPARENT,
            textColor = Color.parseColor("#1F2937"),
            contentDesc = "VoiceBubble 文書校正・敬語化",
        ).apply {
            setOnClickListener { launchTextRewrite() }
        }

        container.addView(pasteBtn, chipLayoutParams(endMarginDp = 4))
        container.addView(undoBtn, chipLayoutParams(endMarginDp = 4))
        container.addView(
            micBtn,
            LinearLayout.LayoutParams(dp(30), dp(30)).apply {
                gravity = Gravity.CENTER_VERTICAL
                marginEnd = dp(4)
            },
        )
        container.addView(rewriteBtn, chipLayoutParams(endMarginDp = 4))
        updateUndoButtonVisibility()
        updatePastePendingButtonVisibility()
    }

    fun onStartInputView() {
        registerReceiverIfNeeded()
        val now = SystemClock.elapsedRealtime()
        // 古くなった Undo 状態は期限切れなら消す
        val snap = activeUndoSnapshot
        if (snap != null && now - snap.createdAtMs > UNDO_TTL_MS) {
            clearUndoState()
        } else {
            updateUndoButtonVisibility()
        }
        // フォーカス外れ等で保留中の音声入力があれば、入力欄復帰時に自動反映を試す
        if (LeminoVoiceBubbleContract.isPendingInsertValid(pendingInsert, now, PENDING_INSERT_TTL_MS)) {
            updatePastePendingButtonVisibility()
            mainHandler.removeCallbacks(autoCommitPendingRunnable)
            mainHandler.postDelayed(autoCommitPendingRunnable, AUTO_COMMIT_RESUME_DELAY_MS)
        } else if (pendingInsert != null) {
            clearPendingInsert()
        }
    }

    fun detach() {
        mainHandler.removeCallbacks(clearUndoRunnable)
        mainHandler.removeCallbacks(clearPendingInsertRunnable)
        mainHandler.removeCallbacks(autoCommitPendingRunnable)
        mainHandler.removeCallbacks(resetVoiceStateRunnable)
        mainHandler.removeCallbacks(stopFallbackRunnable)
        pendingStopFallbackIntent = null
        if (receiverRegistered) {
            try {
                context.unregisterReceiver(resultReceiver)
            } catch (_: Exception) {
            }
            receiverRegistered = false
        }
        undoButtonView = null
        pastePendingButtonView = null
        voiceBubbleIconView = null
    }

    private fun registerReceiverIfNeeded() {
        if (receiverRegistered) return
        val filter = IntentFilter(LeminoVoiceBubbleContract.REPLY_ACTION)
        ContextCompat.registerReceiver(
            context,
            resultReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED,
        )
        receiverRegistered = true
    }

    private fun launchVoiceInput() {
        if (currentVoiceState == LeminoVoiceBubbleIconView.VisualState.RECORDING) {
            // 録音中の2回目タップは新しい UUID で上書きせず、既存 requestId を維持する
            val activeRequestId = pendingVoiceRequestId?.takeIf { it.isNotBlank() }
                ?: UUID.randomUUID().toString().also { pendingVoiceRequestId = it }

            // Obsidian 等の WebView フォーカスを外さないよう Broadcast で停止する
            val stopBroadcast = Intent(LeminoVoiceBubbleContract.ACTION_IME_VOICE_CONTROL).apply {
                setPackage(LeminoVoiceBubbleContract.VOICE_BUBBLE_PACKAGE)
                putExtra(LeminoVoiceBubbleContract.EXTRA_CONTROL_COMMAND, LeminoVoiceBubbleContract.CMD_STOP)
                putExtra(LeminoVoiceBubbleContract.EXTRA_REQUEST_ID, activeRequestId)
                putExtra(LeminoVoiceBubbleContract.EXTRA_REPLY_PACKAGE, LeminoVoiceBubbleContract.REPLY_PACKAGE)
                putExtra(LeminoVoiceBubbleContract.EXTRA_REPLY_ACTION, LeminoVoiceBubbleContract.REPLY_ACTION)
            }
            // 万一 Broadcast が届かなかった場合のみ 1 秒後に Activity 経由でフォールバック停止する
            pendingStopFallbackIntent = Intent(LeminoVoiceBubbleContract.ACTION_IME_VOICE_INPUT).apply {
                setPackage(LeminoVoiceBubbleContract.VOICE_BUBBLE_PACKAGE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                putExtra(LeminoVoiceBubbleContract.EXTRA_REQUEST_ID, activeRequestId)
                putExtra(LeminoVoiceBubbleContract.EXTRA_REPLY_PACKAGE, LeminoVoiceBubbleContract.REPLY_PACKAGE)
                putExtra(LeminoVoiceBubbleContract.EXTRA_REPLY_ACTION, LeminoVoiceBubbleContract.REPLY_ACTION)
            }
            mainHandler.removeCallbacks(stopFallbackRunnable)
            mainHandler.postDelayed(stopFallbackRunnable, STOP_BROADCAST_FALLBACK_MS)
            try {
                context.sendBroadcast(stopBroadcast)
            } catch (_: Exception) {
                mainHandler.removeCallbacks(stopFallbackRunnable)
                pendingStopFallbackIntent?.let { startBridgeActivity(it) }
                pendingStopFallbackIntent = null
            }
            return
        }

        val requestId = UUID.randomUUID().toString()
        pendingVoiceRequestId = requestId
        val intent = Intent(LeminoVoiceBubbleContract.ACTION_IME_VOICE_INPUT).apply {
            setPackage(LeminoVoiceBubbleContract.VOICE_BUBBLE_PACKAGE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            putExtra(LeminoVoiceBubbleContract.EXTRA_REQUEST_ID, requestId)
            putExtra(LeminoVoiceBubbleContract.EXTRA_REPLY_PACKAGE, LeminoVoiceBubbleContract.REPLY_PACKAGE)
            putExtra(LeminoVoiceBubbleContract.EXTRA_REPLY_ACTION, LeminoVoiceBubbleContract.REPLY_ACTION)
        }
        startBridgeActivity(intent)
    }

    private fun launchTextRewrite() {
        val ic = inputConnectionProvider()
        if (ic == null) {
            Toast.makeText(context, "入力欄が見つかりません", Toast.LENGTH_SHORT).show()
            return
        }
        val selected = try {
            ic.getSelectedText(0)
        } catch (_: Exception) {
            null
        }
        val before = try {
            ic.getTextBeforeCursor(LeminoVoiceBubbleContract.MAX_BEFORE_CURSOR_CHARS, 0)
        } catch (_: Exception) {
            null
        }

        val target = LeminoVoiceBubbleContract.extractRewriteTarget(selected, before)
        if (target == null) {
            Toast.makeText(context, "校正・敬語化するテキストがありません", Toast.LENGTH_SHORT).show()
            return
        }

        val requestId = UUID.randomUUID().toString()
        pendingRewriteRequestId = requestId
        pendingRewriteTarget = target

        val intent = Intent(LeminoVoiceBubbleContract.ACTION_IME_TEXT_REWRITE).apply {
            setPackage(LeminoVoiceBubbleContract.VOICE_BUBBLE_PACKAGE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            putExtra(LeminoVoiceBubbleContract.EXTRA_REQUEST_ID, requestId)
            putExtra(LeminoVoiceBubbleContract.EXTRA_SOURCE_TEXT, target.text)
            putExtra(LeminoVoiceBubbleContract.EXTRA_REPLY_PACKAGE, LeminoVoiceBubbleContract.REPLY_PACKAGE)
            putExtra(LeminoVoiceBubbleContract.EXTRA_REPLY_ACTION, LeminoVoiceBubbleContract.REPLY_ACTION)
        }
        startBridgeActivity(intent)
    }

    private fun startBridgeActivity(intent: Intent) {
        try {
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(
                context,
                "VoiceBubble（1.8.0以降）がインストールされていません",
                Toast.LENGTH_LONG,
            ).show()
        } catch (e: Exception) {
            Toast.makeText(
                context,
                "VoiceBubble 連携に失敗しました: ${e.message}",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun handleVoiceBubbleResult(intent: Intent) {
        val mode = intent.getStringExtra(LeminoVoiceBubbleContract.EXTRA_MODE).orEmpty()
        val requestId = intent.getStringExtra(LeminoVoiceBubbleContract.EXTRA_REQUEST_ID).orEmpty()

        if (mode == LeminoVoiceBubbleContract.MODE_VOICE_STATE) {
            val stateStr = intent.getStringExtra(LeminoVoiceBubbleContract.EXTRA_STATE).orEmpty()
            val elapsedSec = intent.getIntExtra(LeminoVoiceBubbleContract.EXTRA_ELAPSED_SEC, 0)
            val amplitude = intent.getIntExtra(LeminoVoiceBubbleContract.EXTRA_AMPLITUDE, 0)
            val next = when (stateStr) {
                LeminoVoiceBubbleContract.STATE_RECORDING -> LeminoVoiceBubbleIconView.VisualState.RECORDING
                LeminoVoiceBubbleContract.STATE_PROCESSING -> LeminoVoiceBubbleIconView.VisualState.PROCESSING
                else -> LeminoVoiceBubbleIconView.VisualState.IDLE
            }
            if (next != LeminoVoiceBubbleIconView.VisualState.RECORDING) {
                mainHandler.removeCallbacks(stopFallbackRunnable)
                pendingStopFallbackIntent = null
            }
            updateVoiceIconState(next, elapsedSec, amplitude)
            return
        }

        val resultText = intent.getStringExtra(LeminoVoiceBubbleContract.EXTRA_RESULT_TEXT).orEmpty()
        if (resultText.isEmpty()) return

        if (mode == LeminoVoiceBubbleContract.MODE_VOICE) {
            if (!LeminoVoiceBubbleContract.shouldAcceptVoiceResult(pendingVoiceRequestId, requestId)) return
            mainHandler.removeCallbacks(stopFallbackRunnable)
            pendingStopFallbackIntent = null
            pendingVoiceRequestId = null

            val usedEngine = intent.getStringExtra(LeminoVoiceBubbleContract.EXTRA_USED_ENGINE).orEmpty()
            val reconverter = kirinkiReconverter
            val scope = coroutineScope
            // Kirinki 出力の自動読み戻し再変換は日常語誤爆（柱頭情勢・ハラキン等）を防ぐため既定 OFF とし、
            // VoiceBubble からの結果をそのまま入力欄へ反映する。
            if (enableKirinkiAutoReconvert && usedEngine == LeminoVoiceBubbleContract.ENGINE_KIRINKI && reconverter != null && scope != null) {
                updateVoiceIconState(LeminoVoiceBubbleIconView.VisualState.PROCESSING, 0, 0)
                val leftContext = try {
                    inputConnectionProvider()?.getTextBeforeCursor(32, 0)?.toString().orEmpty()
                } catch (_: Exception) {
                    ""
                }
                scope.launch {
                    val finalText = runCatching { reconverter(resultText, leftContext) }.getOrDefault(resultText)
                    updateVoiceIconState(LeminoVoiceBubbleIconView.VisualState.IDLE, 0, 0)
                    val originalForUndo = if (finalText != resultText) resultText else null
                    commitVoiceResult(finalText, originalForUndo)
                }
                return
            }

            updateVoiceIconState(LeminoVoiceBubbleIconView.VisualState.IDLE, 0, 0)
            commitVoiceResult(resultText, originalBeforeReconvert = null)
            return
        }

        val ic = inputConnectionProvider() ?: run {
            Toast.makeText(
                context,
                "入力欄へ反映できなかったためクリップボードに保存しました",
                Toast.LENGTH_SHORT,
            ).show()
            return
        }

        when (mode) {
            LeminoVoiceBubbleContract.MODE_REWRITE -> {
                if (pendingRewriteRequestId == null || pendingRewriteRequestId != requestId) return
                val target = pendingRewriteTarget
                pendingRewriteRequestId = null
                pendingRewriteTarget = null

                ic.beginBatchEdit()
                try {
                    ic.finishComposingText()
                    if (target != null && target.isSelection) {
                        ic.commitText(resultText, 1)
                        saveUndoSnapshot(target.text, resultText)
                    } else if (target != null) {
                        val beforeActual = ic.getTextBeforeCursor(target.text.length, 0)
                        if (LeminoVoiceBubbleContract.canReplaceBeforeCursor(beforeActual, target.text)) {
                            ic.deleteSurroundingText(target.text.length, 0)
                            ic.commitText(resultText, 1)
                            saveUndoSnapshot(target.text, resultText)
                        } else {
                            // 画面状態が変わっていた場合は安全のため削除せずカーソル位置に挿入
                            ic.commitText(resultText, 1)
                            Toast.makeText(
                                context,
                                "元の文が見つからないためカーソル位置へ挿入しました（コピー済み）",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    } else {
                        ic.commitText(resultText, 1)
                    }
                } finally {
                    ic.endBatchEdit()
                }
            }
        }
    }

    private fun commitVoiceResult(
        resultText: String,
        originalBeforeReconvert: String?,
    ) {
        val ic = inputConnectionProvider()
        if (ic == null) {
            savePendingInsert(resultText)
            return
        }
        val committed = commitTextSafely(ic, resultText)
        if (committed) {
            clearPendingInsert()
            if (originalBeforeReconvert != null && originalBeforeReconvert != resultText) {
                activeUndoSnapshot = LeminoVoiceBubbleContract.UndoSnapshot(
                    originalText = originalBeforeReconvert,
                    replacedText = resultText,
                    createdAtMs = SystemClock.elapsedRealtime(),
                )
                mainHandler.removeCallbacks(clearUndoRunnable)
                mainHandler.postDelayed(clearUndoRunnable, UNDO_TTL_MS)
                updateUndoButtonVisibility()
                Toast.makeText(
                    context,
                    "オフライン変換を反映しました（「↩ 戻す」で元の文へ戻せます）",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        } else {
            savePendingInsert(resultText)
        }
    }

    private fun saveUndoSnapshot(originalText: String, replacedText: String) {
        activeUndoSnapshot = LeminoVoiceBubbleContract.UndoSnapshot(
            originalText = originalText,
            replacedText = replacedText,
            createdAtMs = SystemClock.elapsedRealtime(),
        )
        mainHandler.removeCallbacks(clearUndoRunnable)
        mainHandler.postDelayed(clearUndoRunnable, UNDO_TTL_MS)
        updateUndoButtonVisibility()
        Toast.makeText(
            context,
            "置き換えました（「↩ 戻す」で復元できます）",
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun performUndo() {
        val snap = activeUndoSnapshot ?: return
        val ic = inputConnectionProvider() ?: run {
            Toast.makeText(context, "元の入力欄が見つかりません", Toast.LENGTH_SHORT).show()
            clearUndoState()
            return
        }
        val beforeActual = try {
            ic.getTextBeforeCursor(snap.replacedText.length, 0)
        } catch (_: Exception) {
            null
        }
        if (LeminoVoiceBubbleContract.canReplaceBeforeCursor(beforeActual, snap.replacedText)) {
            ic.beginBatchEdit()
            try {
                ic.deleteSurroundingText(snap.replacedText.length, 0)
                ic.commitText(snap.originalText, 1)
            } finally {
                ic.endBatchEdit()
            }
            Toast.makeText(context, "元の文章に戻しました", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(
                context,
                "編集内容が変わったため自動復元できませんでした",
                Toast.LENGTH_SHORT,
            ).show()
        }
        clearUndoState()
    }

    private fun clearUndoState() {
        mainHandler.removeCallbacks(clearUndoRunnable)
        activeUndoSnapshot = null
        updateUndoButtonVisibility()
    }

    private fun updateVoiceIconState(
        state: LeminoVoiceBubbleIconView.VisualState,
        elapsedSec: Int,
        amplitude: Int,
    ) {
        currentVoiceState = state
        mainHandler.removeCallbacks(resetVoiceStateRunnable)
        if (state != LeminoVoiceBubbleIconView.VisualState.IDLE) {
            mainHandler.postDelayed(resetVoiceStateRunnable, VOICE_STATE_TIMEOUT_MS)
        }
        voiceBubbleIconView?.let { view ->
            view.updateState(state, amplitude)
            view.contentDescription = when (state) {
                LeminoVoiceBubbleIconView.VisualState.RECORDING -> "VoiceBubble 録音中（${elapsedSec}秒・タップで停止）"
                LeminoVoiceBubbleIconView.VisualState.PROCESSING -> "VoiceBubble 文字起こし中"
                LeminoVoiceBubbleIconView.VisualState.IDLE -> "VoiceBubble 音声入力"
            }
        }
    }

    private fun commitTextSafely(ic: InputConnection, text: String): Boolean {
        return try {
            ic.beginBatchEdit()
            try {
                ic.finishComposingText()
                ic.commitText(text, 1)
            } finally {
                ic.endBatchEdit()
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun savePendingInsert(text: String) {
        pendingInsert = LeminoVoiceBubbleContract.PendingInsert(
            text = text,
            createdAtMs = SystemClock.elapsedRealtime(),
        )
        mainHandler.removeCallbacks(clearPendingInsertRunnable)
        mainHandler.postDelayed(clearPendingInsertRunnable, PENDING_INSERT_TTL_MS)
        updatePastePendingButtonVisibility()
        Toast.makeText(
            context,
            "入力欄に戻ると自動入力します（「📋 貼り付け」も使えます）",
            Toast.LENGTH_LONG,
        ).show()
    }

    private fun tryCommitPendingInsert(fromAutoResume: Boolean) {
        val pending = pendingInsert ?: return
        val now = SystemClock.elapsedRealtime()
        if (!LeminoVoiceBubbleContract.isPendingInsertValid(pending, now, PENDING_INSERT_TTL_MS)) {
            clearPendingInsert()
            return
        }
        val ic = inputConnectionProvider()
        if (ic == null) {
            if (!fromAutoResume) {
                Toast.makeText(context, "入力欄をタップしてからもう一度押してください", Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (commitTextSafely(ic, pending.text)) {
            clearPendingInsert()
            if (fromAutoResume) {
                Toast.makeText(context, "音声入力を反映しました", Toast.LENGTH_SHORT).show()
            }
        } else if (!fromAutoResume) {
            Toast.makeText(context, "入力欄をタップしてからもう一度押してください", Toast.LENGTH_SHORT).show()
        }
    }

    private fun clearPendingInsert() {
        mainHandler.removeCallbacks(clearPendingInsertRunnable)
        mainHandler.removeCallbacks(autoCommitPendingRunnable)
        pendingInsert = null
        updatePastePendingButtonVisibility()
    }

    private fun updatePastePendingButtonVisibility() {
        pastePendingButtonView?.visibility = if (pendingInsert != null) View.VISIBLE else View.GONE
    }

    private fun updateUndoButtonVisibility() {
        undoButtonView?.visibility = if (activeUndoSnapshot != null) View.VISIBLE else View.GONE
    }

    private fun createChipButton(
        label: String,
        bgColor: Int,
        textColor: Int,
        contentDesc: String,
    ): TextView {
        return TextView(context).apply {
            text = label
            contentDescription = contentDesc
            gravity = Gravity.CENTER
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (label.length > 2) 11.5f else 16f)
            val padH = dp(if (label.length > 2) 8 else 6)
            val padV = dp(4)
            setPadding(padH, padV, padH, padV)
            minWidth = dp(if (label.length > 2) 56 else 32)
            minHeight = dp(32)
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(12).toFloat()
            }
            isClickable = true
            isFocusable = true
        }
    }

    private fun chipLayoutParams(endMarginDp: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            gravity = Gravity.CENTER_VERTICAL
            marginEnd = dp(endMarginDp)
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics,
        ).toInt()

    companion object {
        private const val TAG_ATTACHED = "lemino_voice_bubble_bar_attached"
        private const val UNDO_TTL_MS = 60_000L
        private const val PENDING_INSERT_TTL_MS = LeminoVoiceBubbleContract.DEFAULT_PENDING_INSERT_TTL_MS
        private const val AUTO_COMMIT_RESUME_DELAY_MS = 120L
        private const val VOICE_STATE_TIMEOUT_MS = 90_000L
        private const val STOP_BROADCAST_FALLBACK_MS = 1_000L
    }
}
