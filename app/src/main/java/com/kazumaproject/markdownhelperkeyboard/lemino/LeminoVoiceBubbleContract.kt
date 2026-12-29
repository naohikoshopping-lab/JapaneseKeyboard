package com.kazumaproject.markdownhelperkeyboard.lemino

/**
 * VoiceBubble（com.voicebubble.app）との Intent / Broadcast 連携契約および
 * 対象テキスト抽出・置換安全性判定の純粋ロジック。
 *
 * Lemino IME 本体は INTERNET 権限ゼロを維持したまま、明示的 Intent のみで連携する。
 */
object LeminoVoiceBubbleContract {
    const val VOICE_BUBBLE_PACKAGE = "com.voicebubble.app"
    const val REPLY_PACKAGE = "com.lemino.ime"
    const val REPLY_ACTION = "com.lemino.ime.action.VOICE_BUBBLE_RESULT"

    const val ACTION_IME_VOICE_INPUT = "com.voicebubble.app.action.IME_VOICE_INPUT"
    const val ACTION_IME_VOICE_CONTROL = "com.voicebubble.app.action.IME_VOICE_CONTROL"
    const val ACTION_IME_TEXT_REWRITE = "com.voicebubble.app.action.IME_TEXT_REWRITE"

    const val EXTRA_CONTROL_COMMAND = "control_command"
    const val CMD_STOP = "stop"
    const val ENGINE_KIRINKI = "kirinki"

    const val EXTRA_REQUEST_ID = "request_id"
    const val EXTRA_REPLY_PACKAGE = "reply_package"
    const val EXTRA_REPLY_ACTION = "reply_action"
    const val EXTRA_SOURCE_TEXT = "source_text"

    const val EXTRA_MODE = "mode"
    const val EXTRA_STYLE = "style"
    const val EXTRA_RESULT_TEXT = "result_text"
    const val EXTRA_USED_ENGINE = "used_engine"
    const val EXTRA_FALLBACK_NOTICE = "fallback_notice"
    const val EXTRA_STATE = "state"
    const val EXTRA_ELAPSED_SEC = "elapsed_sec"
    const val EXTRA_AMPLITUDE = "amplitude"

    const val MODE_VOICE = "voice"
    const val MODE_VOICE_STATE = "voice_state"
    const val MODE_REWRITE = "rewrite"

    const val STATE_IDLE = "idle"
    const val STATE_RECORDING = "recording"
    const val STATE_PROCESSING = "processing"

    const val MAX_BEFORE_CURSOR_CHARS = 300

    data class RewriteTarget(
        val text: String,
        val isSelection: Boolean,
    )

    data class UndoSnapshot(
        val originalText: String,
        val replacedText: String,
        val createdAtMs: Long,
    )

    data class PendingInsert(
        val text: String,
        val createdAtMs: Long,
    )

    const val DEFAULT_PENDING_INSERT_TTL_MS = 30_000L

    /**
     * 音声入力結果の request_id を照合する。
     * 待機中 ID 未設定時や送信側 ID が空の旧バージョン互換時は許容し、両方ある場合のみ一致を要求する。
     */
    fun shouldAcceptVoiceResult(pendingRequestId: String?, incomingRequestId: String): Boolean {
        if (pendingRequestId.isNullOrBlank()) return true
        if (incomingRequestId.isBlank()) return true
        return pendingRequestId == incomingRequestId
    }

    /**
     * フォーカス外れ等で保留した音声入力テキストがまだ有効期限内かを判定する。
     */
    fun isPendingInsertValid(
        pending: PendingInsert?,
        nowMs: Long,
        ttlMs: Long = DEFAULT_PENDING_INSERT_TTL_MS,
    ): Boolean {
        if (pending == null || pending.text.isEmpty()) return false
        val elapsed = nowMs - pending.createdAtMs
        return elapsed in 0..ttlMs
    }

    /**
     * 選択中テキストがあればそれを最優先し、未選択時はカーソル直前の文を抽出する。
     */
    fun extractRewriteTarget(
        selectedText: CharSequence?,
        textBeforeCursor: CharSequence?,
        maxChars: Int = MAX_BEFORE_CURSOR_CHARS,
    ): RewriteTarget? {
        val selected = selectedText?.toString().orEmpty()
        if (selected.isNotBlank()) {
            return RewriteTarget(text = selected, isSelection = true)
        }
        val before = textBeforeCursor?.toString().orEmpty()
        if (before.isBlank()) return null

        val sentence = extractLastSentence(before, maxChars)
        if (sentence.isBlank()) return null
        return RewriteTarget(text = sentence, isSelection = false)
    }

    /**
     * カーソル直前の文字列から最後の 1 文（改行、または直前の句点「。」「！」「？」より後ろ）を取り出す。
     * 末尾がちょうど句点の場合はその文全体を含める。
     */
    fun extractLastSentence(textBeforeCursor: String, maxChars: Int = MAX_BEFORE_CURSOR_CHARS): String {
        val trimmedEnd = textBeforeCursor.trimEnd()
        if (trimmedEnd.isEmpty()) return ""

        val window = if (trimmedEnd.length > maxChars) {
            trimmedEnd.takeLast(maxChars)
        } else {
            trimmedEnd
        }

        // 末尾文字を除いた範囲で、直前の文区切り（改行 / 句点 / 感嘆符 / 疑問符）を探す
        val searchEndExclusive = (window.length - 1).coerceAtLeast(0)
        var boundaryIndex = -1
        for (i in searchEndExclusive - 1 downTo 0) {
            val ch = window[i]
            if (ch == '\n' || ch == '\r' || ch == '。' || ch == '！' || ch == '？' || ch == '!' || ch == '?') {
                boundaryIndex = i
                break
            }
        }
        val raw = if (boundaryIndex >= 0) {
            window.substring(boundaryIndex + 1)
        } else {
            window
        }
        return raw.trimStart()
    }

    /**
     * カーソル直前の実際の文字列が期待テキストと一致しているときだけ削除置換を許可する。
     */
    fun canReplaceBeforeCursor(actualBeforeCursor: CharSequence?, expectedText: String): Boolean {
        if (expectedText.isEmpty()) return false
        val actual = actualBeforeCursor?.toString() ?: return false
        return actual == expectedText
    }
}
