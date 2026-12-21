package com.aniob.app.provider

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Kinds of user data a model request carried, declared by the call site that built the
 * request. Categories only — never content: the ledger records *that* screen text or a
 * screenshot left the device, never what was in it.
 */
enum class EgressDataCategory {
    /** The user's own prompt/task text for this request. */
    USER_PROMPT,

    /** Earlier conversation turns were included beyond the current prompt. */
    CONVERSATION_HISTORY,

    /** On-screen text (accessibility observation) was included in the prompt. */
    SCREEN_TEXT,

    /** A screenshot image was attached to the request. */
    SCREENSHOT,

    /** Notification text was included in the prompt. */
    NOTIFICATION_TEXT,

    /** File/document content was included in the prompt. */
    FILE_CONTENT
}

data class EgressEvent(
    val timestamp: Long = System.currentTimeMillis(),
    val provider: String,
    val model: String,
    val promptChars: Int,
    val completionChars: Int,
    val latencyMs: Long,
    /** Data categories the request carried; empty for legacy call sites that did not declare. */
    val dataCategories: Set<EgressDataCategory> = emptySet()
)

object AniobEgressLedger {
    private const val MAX_LEDGER_EVENTS = 500
    private val ringBuffer = ArrayDeque<EgressEvent>(MAX_LEDGER_EVENTS + 1)
    private var runningPromptChars: Long = 0L
    private var runningCompletionChars: Long = 0L
    private val _events = MutableStateFlow<List<EgressEvent>>(emptyList())
    val events: StateFlow<List<EgressEvent>> = _events.asStateFlow()

    @Synchronized
    fun record(
        provider: String,
        model: String,
        promptChars: Int,
        completionChars: Int,
        latencyMs: Long,
        dataCategories: Set<EgressDataCategory> = emptySet()
    ) {
        val event = EgressEvent(
            provider = provider,
            model = model,
            promptChars = promptChars,
            completionChars = completionChars,
            latencyMs = latencyMs,
            dataCategories = dataCategories
        )
        if (ringBuffer.size >= MAX_LEDGER_EVENTS && ringBuffer.isNotEmpty()) {
            val evicted = ringBuffer.removeFirst()
            runningPromptChars = (runningPromptChars - evicted.promptChars).coerceAtLeast(0L)
            runningCompletionChars = (runningCompletionChars - evicted.completionChars).coerceAtLeast(0L)
        }
        ringBuffer.addLast(event)
        runningPromptChars += promptChars
        runningCompletionChars += completionChars
        _events.value = ringBuffer.toList()
    }

    @Synchronized
    fun getTotalEgressCount(): Int = ringBuffer.size

    @Synchronized
    fun getTotalPromptChars(): Int = runningPromptChars.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

    @Synchronized
    fun getTotalCompletionChars(): Int = runningCompletionChars.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

    /** How many recorded requests carried [category] — the per-category egress count. */
    @Synchronized
    fun countByCategory(category: EgressDataCategory): Int =
        ringBuffer.count { category in it.dataCategories }

    @Synchronized
    fun clear() {
        ringBuffer.clear()
        runningPromptChars = 0L
        runningCompletionChars = 0L
        _events.value = emptyList()
    }
}
