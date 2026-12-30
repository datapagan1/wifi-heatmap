package dev.datapagan.heatmap

import java.util.Locale

private const val MILLIS_PER_SECOND = 1000.0

internal enum class ImuKind(val label: String) {
    ACCEL("Uncalibrated accel"),
    GYRO("Uncalibrated gyro"),
}

/** Counts deliveries, never reads sensor values. All calls and callbacks use the main thread. */
internal class ImuProbe(
    private val nowMs: () -> Long,
    register: (ImuKind, () -> Unit) -> (() -> Unit)?,
) {
    private val channels = ImuKind.entries.map { Channel(it, register) }
    private var started = false

    fun start() {
        if (started) return
        started = true
        channels.forEach { it.start(nowMs()) }
    }

    fun stop() {
        if (!started) return
        started = false
        channels.forEach { it.stop(nowMs()) }
    }

    fun summary(): String =
        "IMU listener experiment: on (125 Hz requested)\n" +
            channels.joinToString("\n") { it.summary(nowMs()) }

    private class Channel(
        private val kind: ImuKind,
        private val register: (ImuKind, () -> Unit) -> (() -> Unit)?,
    ) {
        private var unregister: (() -> Unit)? = null
        private var generation = 0L
        private var since = 0L
        private var elapsed = 0L
        private var samples = 0L
        private var successes = 0
        private var failures = 0

        fun start(now: Long) {
            val epoch = ++generation
            unregister =
                runCatching {
                    register(kind) { if (epoch == generation && unregister != null) samples++ }
                }
                    .getOrNull()
            if (unregister == null) {
                failures++
            } else {
                since = now
                successes++
            }
        }

        fun stop(now: Long) {
            val cleanup = unregister ?: return
            unregister = null
            elapsed += (now - since).coerceAtLeast(0)
            runCatching(cleanup)
        }

        fun summary(now: Long): String {
            val duration = elapsed + if (unregister == null) 0 else (now - since).coerceAtLeast(0)
            val rate =
                if (duration > 0)
                    String.format(Locale.ROOT, "%.1f Hz", samples * MILLIS_PER_SECOND / duration)
                else "n/a"
            return "${kind.label}: registered $successes · failed/unavailable $failures · " +
                "$samples deliveries · $rate"
        }
    }
}
