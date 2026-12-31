package dev.datapagan.heatmap.tracking

import java.util.Locale

private const val MILLIS_PER_SECOND = 1000.0

private enum class TimingPhase {
    Initializing,
    Resuming,
    Usable,
    Lost,
}

/** Observed foreground tracking-state durations, excluding deliberate lifecycle pauses. */
internal class TrackingDurations {
    private var lastAt: Long? = null
    private var phase = TimingPhase.Initializing
    private var everTracked = false
    private var activeMs = 0L
    private var startupMs = 0L
    private var resumeMs = 0L
    private var lostMs = 0L
    private var currentLossMs = 0L
    private var longestLossMs = 0L
    private var reason = "NO_REASON"
    private val byReason = mutableMapOf<String, Long>()

    /** Advance only when the observed state changes or the foreground session ends. */
    private fun advance(now: Long) {
        val last = lastAt ?: return
        val dt = (now - last).coerceAtLeast(0)
        lastAt = maxOf(now, last)
        activeMs += dt
        when (phase) {
            TimingPhase.Initializing -> startupMs += dt
            TimingPhase.Resuming -> resumeMs += dt
            TimingPhase.Lost -> {
                lostMs += dt
                currentLossMs += dt
                longestLossMs = maxOf(longestLossMs, currentLossMs)
                byReason[reason] = byReason.getOrDefault(reason, 0) + dt
            }
            TimingPhase.Usable -> Unit
        }
    }

    @Synchronized
    fun resume(now: Long) {
        if (lastAt != null) return
        lastAt = now
        currentLossMs = 0
        phase = if (everTracked) TimingPhase.Resuming else TimingPhase.Initializing
    }

    @Synchronized
    fun observe(tracked: Boolean, failure: String, now: Long) {
        if (lastAt == null) return
        advance(now)
        if (tracked) {
            everTracked = true
            phase = TimingPhase.Usable
            currentLossMs = 0
        } else if (phase == TimingPhase.Usable || phase == TimingPhase.Lost) {
            phase = TimingPhase.Lost
            reason = if (failure == "NONE") "NO_REASON" else failure
        }
    }

    @Synchronized
    fun pause(now: Long) {
        advance(now)
        lastAt = null
        currentLossMs = 0
    }

    /** Include the currently open interval without changing the observation clock. */
    @Synchronized
    fun summary(now: Long): String {
        val pending = lastAt?.let { (now - it).coerceAtLeast(0) } ?: 0L
        val pendingLoss = if (phase == TimingPhase.Lost) pending else 0L
        val reasons = byReason.toMutableMap()
        if (pendingLoss > 0) reasons[reason] = reasons.getOrDefault(reason, 0) + pendingLoss
        val startup = startupMs + if (phase == TimingPhase.Initializing) pending else 0
        val resumed = resumeMs + if (phase == TimingPhase.Resuming) pending else 0
        val longest = maxOf(longestLossMs, currentLossMs + pendingLoss)
        return buildString {
            appendLine("Foreground walk: ${(activeMs + pending).seconds()}")
            appendLine(
                "Before first usable pose: ${startup.seconds()}" +
                    if (everTracked) "" else " (not yet tracked)"
            )
            appendLine("Resume initialization: ${resumed.seconds()}")
            appendLine(
                "Observed loss time: ${(lostMs + pendingLoss).seconds()}" +
                    " · longest: ${longest.seconds()}"
            )
            if (reasons.isNotEmpty())
                append(
                    reasons.entries.joinToString(", ", "Loss time by reason: ") {
                        "${it.key.lowercase().replace('_', ' ')}: ${it.value.seconds()}"
                    }
                )
        }
            .trimEnd()
    }

    private fun Long.seconds(): String =
        String.format(Locale.ROOT, "%.2f s", this / MILLIS_PER_SECOND)
}
