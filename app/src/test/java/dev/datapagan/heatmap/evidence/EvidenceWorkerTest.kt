package dev.datapagan.heatmap.evidence

import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class EvidenceWorkerTest {
    @Test
    fun refusesSecondFrameWhileBusyAndDrainsBeforeSnapshot() {
        val worker = EvidenceWorker()
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val done = AtomicInteger()
        try {
            assertTrue(
                worker.offer {
                    entered.countDown()
                    check(unblock.await(2, TimeUnit.SECONDS))
                    done.incrementAndGet()
                }
            )
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(worker.busy)
            assertFalse(worker.offer { done.addAndGet(100) })
            unblock.countDown()
            worker.awaitIdle()
            assertEquals(1, done.get())
            assertFalse(worker.busy)
            assertTrue(worker.offer { done.incrementAndGet() })
            worker.awaitIdle()
            assertEquals(2, done.get())
        } finally {
            unblock.countDown()
            worker.release()
        }
        assertFalse(worker.offer { done.incrementAndGet() })
        assertTrue(worker.report, worker.report.contains("4/2/2/0"))
    }

    @Test
    fun failedWorkIsCountedAndStillPropagates() {
        val worker = EvidenceWorker()
        try {
            assertTrue(worker.offer { error("synthetic") })
            assertThrows(ExecutionException::class.java) { worker.awaitIdle() }
            assertTrue(worker.report, worker.report.contains("1/0/0/1"))
            assertFalse(worker.report.contains("synthetic"))
        } finally {
            worker.release()
        }
    }
}
