package dev.datapagan.heatmap

import dev.datapagan.heatmap.tracking.Tracking
import dev.datapagan.heatmap.tracking.freshPosition
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot

private const val LOOP_MILLIS_PER_SECOND = 1000.0

private fun Point3.finite() = p.x.isFinite() && p.y.isFinite() && z.isFinite()

internal data class LoopMark(
    val position: Point3,
    val observedAtMs: Long,
    val generation: Long,
    val losses: Int,
)

/** Optional in-memory same-mark trial. Only its completed scalar result goes in the report. */
internal data class LoopCheck(val mark: LoopMark? = null, val report: String? = null) {
    fun start(tracking: Tracking, generation: Long, nowMs: Long): LoopCheck {
        val point = tracking.freshPosition(nowMs)?.takeIf { it.finite() }
        val observed = tracking.observedAtMs
        return if (point == null || observed == null) {
            LoopCheck(report = "Loop check unavailable: wait for fresh tracking.")
        } else LoopCheck(LoopMark(point, observed, generation, tracking.health.losses))
    }

    fun observe(tracking: Tracking, generation: Long): LoopCheck {
        val start = mark ?: return this
        return if (generation != start.generation || tracking.health.losses != start.losses)
            cancel("tracking interrupted or camera restarted")
        else this
    }

    fun cancel(reason: String): LoopCheck =
        if (mark == null) this else LoopCheck(report = "Loop check canceled: $reason.")

    fun returned(tracking: Tracking, generation: Long, nowMs: Long): LoopCheck {
        val start = mark ?: return this
        val checked = observe(tracking, generation)
        val point = tracking.freshPosition(nowMs)?.takeIf { it.finite() }
        val observed = tracking.observedAtMs
        return when {
            checked.mark == null -> checked
            point == null || observed == null -> cancel("return pose unavailable")
            observed <= start.observedAtMs -> cancel("return pose is not newer")
            else -> completed(start, point, observed)
        }
    }

    private fun completed(start: LoopMark, point: Point3, observed: Long): LoopCheck {
        val horizontal = (point.p - start.position.p).length()
        val vertical = abs(point.z - start.position.z)
        val displacement = hypot(horizontal, vertical)
        if (!displacement.isFinite()) return cancel("invalid displacement")
        val seconds = (observed - start.observedAtMs) / LOOP_MILLIS_PER_SECOND
        return LoopCheck(
            report =
                String.format(
                    Locale.ROOT,
                    "Same-mark loop (user marked return): horizontal %.2f m · vertical %.2f m · " +
                        "3D %.2f m · %.1f s. AR estimate only; same physical mark and height needed.",
                    horizontal,
                    vertical,
                    displacement,
                    seconds,
                )
        )
    }
}
