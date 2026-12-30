package dev.datapagan.heatmap.overlay

import dev.datapagan.heatmap.Pt
import dev.datapagan.heatmap.Wall
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

internal data class FloorInput(
    val floors: List<List<Pt>>,
    val walls: List<Wall>,
    val readings: List<FloorSignalReading>,
    val radius: Float,
)

internal data class FloorResult(val generation: Long, val atMs: Long, val tile: FloorSignalTile?)

private data class FloorRequest(val generation: Long, val atMs: Long, val input: FloorInput)

private const val MAX_TILE_AGE_MS = 3_000L

/** One computation and one newest pending snapshot. Never retain camera/ARCore objects here. */
internal class ArFloorWork(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val compute: suspend (FloorInput) -> FloorSignalTile? = {
        floorSignalTile(it.floors, it.walls, it.readings, it.radius)
    },
) {
    private val queue = Channel<FloorRequest>(Channel.CONFLATED)
    private val epoch = AtomicLong()
    @Volatile private var latest: FloorResult? = null

    @Volatile
    var failed = false
        private set

    @Suppress("TooGenericExceptionCaught") // Optional background rendering cannot stop a walk.
    private val worker = scope.launch {
        try {
            for (request in queue) {
                if (request.generation != generation) continue
                val tile = compute(request.input)
                if (request.generation == generation)
                    latest = FloorResult(request.generation, request.atMs, tile)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
            latest = null
        }
    }

    val generation: Long
        get() = epoch.get()

    fun submit(generation: Long, atMs: Long, input: FloorInput) {
        if (generation == this.generation) queue.trySend(FloorRequest(generation, atMs, input))
    }

    fun current(now: Long): FloorResult? = latest?.takeIf {
        it.generation == generation && now - it.atMs in 0..MAX_TILE_AGE_MS
    }

    fun invalidate() {
        epoch.incrementAndGet()
        latest = null
    }

    fun close() {
        invalidate()
        queue.close()
        worker.cancel()
        scope.cancel()
    }
}
