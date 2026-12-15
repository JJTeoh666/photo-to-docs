package com.jjteo.phototodocs.ai

/**
 * Progress-based time limits for offline OCR (plan.md 1.6). Work fails when nothing has finished for [stallMs]
 * (a model run, a text batch or an equation token), or after the backstop [limitMs]. A slow but steadily
 * progressing page is never stopped by the stall check, unlike the old fixed 180 s page limit.
 */
internal class OcrWatchdog(
    private val stallMs: Long,
    private val limitMs: Long,
    private val stallMessage: String,
    private val limitMessage: String,
    private val clock: () -> Long,
) {
    private val began = clock()
    @Volatile private var last = began

    /** Records progress. */
    fun beat() { last = clock() }

    /** Why the work should stop now, or null while it is still allowed to run. */
    fun problem(now: Long = clock()): String? = when {
        now - began >= limitMs -> limitMessage
        now - last >= stallMs -> stallMessage
        else -> null
    }

    /** Time left before the backstop limit. */
    fun remainingMs(now: Long = clock()): Long = (limitMs - (now - began)).coerceAtLeast(0)
}
