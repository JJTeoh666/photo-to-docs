package com.jjteo.phototodocs.ai

internal object QwenWire {
    const val HELLO = 1
    const val RUN = 2
    const val STOP = 3
    const val PHASE = 4
    const val RESULT = 5
    const val ERROR = 6
    const val PROGRESS = 7
}

/** Deadlines run in the UI process, independent of blocked native initialization/callbacks. */
internal class QwenWatchdog(private val started: Long) {
    var stage: String = "Connecting to local AI"
        private set
    private var stageStarted = started
    private var progressAt = started
    var characters = 0
        private set
    fun phase(value: String, now: Long) {
        if (stage != value) { stage = value; stageStarted = now; progressAt = now }
    }
    fun progress(count: Int, now: Long) {
        if (count > characters) { characters = count; progressAt = now }
        phase("Writing draft", now)
    }
    fun expired(now: Long): Boolean = now - started >= 180_000 ||
        now - stageStarted >= (if (stage == "Connecting to local AI") 15_000 else if (stage == "Writing draft") 180_000 else 90_000) ||
        (stage == "Writing draft" && now - progressAt >= 45_000)
    fun label(now: Long): String = "$stage · ${(now - stageStarted) / 1000}s" + if (characters > 0) " · $characters characters" else ""
}

internal object QwenBackendPolicy {
    fun gpuVision(manufacturer: String, hardware: String): Boolean =
        manufacturer.contains("qualcomm", true) || manufacturer.equals("qti", true) || hardware.contains("qcom", true)
}
