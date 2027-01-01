package dev.datapagan.heatmap.evidence

import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit.NANOSECONDS

/** At most one depth image in flight. No queue of stale images can accumulate. */
internal class EvidenceWorker {
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var pending: Future<*>? = null
    private var released = false

    private var offered = 0L
    private var refused = 0L
    private var completed = 0L
    private var failed = 0L
    private var peakWait = 0L
    private var peakWork = 0L

    val report: String
        @Synchronized
        get() =
            "batches offered/refused/completed/failed $offered/$refused/$completed/$failed" +
                " · peak dispatch/work ${NANOSECONDS.toMillis(peakWait)}/${NANOSECONDS.toMillis(peakWork)} ms"

    val busy: Boolean
        get() = pending?.isDone == false

    @Synchronized
    fun offer(task: () -> Unit): Boolean {
        offered++
        if (released || busy) {
            refused++
            return false
        }
        val queued = System.nanoTime()
        pending = worker.submit {
            val start = System.nanoTime()
            var success = false
            try {
                task()
                success = true
            } finally {
                val duration = System.nanoTime() - start
                synchronized(this) {
                    if (success) completed++ else failed++
                    peakWait = maxOf(peakWait, start - queued)
                    peakWork = maxOf(peakWork, duration)
                }
            }
        }
        return true
    }

    /**
     * Stop offering images first and wait off the UI/GL threads. Never synchronize this wait: the
     * worker needs the same monitor to publish its counters before the future completes.
     */
    fun awaitIdle() {
        pending?.get()
    }

    @Synchronized
    fun release() {
        released = true
        worker.shutdown()
    }
}
