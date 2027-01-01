package dev.datapagan.heatmap.evidence

import dev.datapagan.heatmap.image
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DepthPixelsTest {
    @Test
    fun paddedStridesAndBufferOffsetAreRespected() {
        val depth = ByteBuffer.allocate(20)
        depth.order(ByteOrder.LITTLE_ENDIAN)
        depth.putShort(1, 1500)
        depth.putShort(5, 3400)
        depth.putShort(11, 0)
        depth.putShort(15, 65000.toShort())
        depth.position(1)
        depth.order(ByteOrder.BIG_ENDIAN)
        val pixels = DepthPixels(depth, 2, 2, 10, 4, 2)
        assertEquals(1500, pixels.sample(0, 0))
        assertEquals(3400, pixels.sample(0, 1))
        assertEquals(0, pixels.sample(1, 0))
        assertEquals(65000, pixels.sample(1, 1))
        assertEquals(1, depth.position())
        assertEquals(ByteOrder.BIG_ENDIAN, depth.order())
        val confidence = ByteBuffer.wrap(byteArrayOf(0, 0, -1, 0, 0, -128, 0, 1))
        assertEquals(128, DepthPixels(confidence, 2, 2, 5, 2, 1).sample(1, 0))
    }

    @Test
    fun everyNewDepthImageIsUsedOnceEvenIfItIsLate() {
        // 30 camera frames a second; every third brings depth that is two frames old.
        for (late in listOf(0L, 2L)) {
            val source = DepthSource("Raw")
            var used = 0
            for (frame in 3L..32L) {
                val depth = frame / 3 * 3 - late
                source.acquisition.observe(frame, 0f, 0f)
                source.attempt()
                if (source.fresh(depth)) {
                    source.used(depth, frame, frame)
                    used++
                }
            }
            assertEquals(10, used)
            assertEquals(
                "Raw depth evidence: no fresh images · 20 old/reprojected images · 0 unavailable · 0 ms behind camera",
                source.toString().lineSequence().first(),
            )
        }
        assertFalse(freshDepth(0, 0))
    }

    @Test
    fun aSourceWithoutImagesStillFollowsTheFloor() {
        val raw = DepthSource("Raw")
        val smoothed = DepthSource("Smoothed")
        // One surface at the height of the camera, one metre away.
        val image = EvidenceFrame(EvidencePoint(0f, 0f, 0f), floatArrayOf(1f, 0f, 0f, 255f), 4, 0)
        val sources = listOf(raw, smoothed)
        fun hitBands(source: DepthSource) =
            source.evidence.snapshot().toList().chunked(11).flatMap { cell ->
                (0 until 8).filter { cell[it + 2] > 0f }
            }
        repeat(4) { sources.integrate(-.7f, sources.map { it to image }) } // a table
        assertEquals(listOf(2), hitBands(raw))
        // Raw depth is missing while the true floor is found, then comes back.
        repeat(3) { sources.integrate(-1.4f, listOf(smoothed to image)) }
        assertEquals(emptyList<Int>(), hitBands(raw))
        sources.integrate(-1.4f, sources.map { it to image })
        assertEquals(listOf(5), hitBands(raw))
        assertEquals(listOf(5), hitBands(smoothed))
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidStrideCannotReadOutsidePlane() {
        DepthPixels(ByteBuffer.allocate(8), 3, 3, 4, 2, 2)
    }

    @Test
    fun retriesUntilEitherSourceIsAdmittedAndCountsMissingConfidenceOnce() {
        val raw = DepthSource("Raw")
        val smooth = DepthSource("Smoothed")
        var lastAdmission = 0L
        for (now in 1000L..1800L step 50) {
            for (source in listOf(raw, smooth)) source.acquisition.observe(now, 0f, 0f)
            if (!wallDepthDue(now, lastAdmission)) continue
            raw.attempt()
            smooth.attempt()
            if (now == 1000L) {
                raw.missing()
                smooth.missing()
            } else if (now == 1050L) {
                assertTrue(raw.fresh(100))
                raw.missingConfidence()
                raw.missing()
                smooth.used(100, 100, now)
                lastAdmission = now
            } else {
                if (raw.fresh(100)) {
                    raw.used(100, 100, now)
                    lastAdmission = now
                }
                assertFalse(smooth.fresh(100))
            }
        }
        // Attempts at 1000, 1050, 1400, 1750 and 1800. Stale pairs retry immediately.
        for (source in listOf(raw, smooth)) {
            val report = source.acquisition.binsReport()
            assertTrue(report, report.contains("0s:1/17/5/0/0"))
        }
        assertTrue(raw.toString().contains("2 old/reprojected images · 2 unavailable"))
        assertTrue(raw.toString().contains("missing confidence (subset): 1"))
        assertTrue(smooth.toString().contains("3 old/reprojected images · 1 unavailable"))
    }

    @Test
    fun saturatedRevisitsAndFloorRestartsCreditTheOriginalBinsAfterDrain() {
        val raw = DepthSource("Raw", DepthEvidence(limit = 1))
        repeat(3) { raw.evidence.updateFloor(0f) }
        val worker = EvidenceWorker()
        fun submit(now: Long, floor: Float) {
            raw.acquisition.observe(now, 0f, 0f)
            raw.attempt()
            val frame =
                EvidenceFrame(
                    EvidencePoint(0f, 1f, 0f),
                    floatArrayOf(1f, 1f, 0f, 255f),
                    4,
                    0,
                    bins = raw.acquisition.bins,
                )
            assertTrue(worker.offer { listOf(raw).integrate(floor, listOf(raw to frame)) })
            raw.used(now, now, now)
            worker.awaitIdle()
        }
        try {
            submit(0, 0f)
            assertTrue(raw.evidence.report.contains("memory budget reached"))
            // The same hit contributes even when the grid can no longer grow.
            submit(30_000, -.5f)
            submit(30_400, -.5f)
            // Third observation confirms the lower floor and clears the previous grid.
            submit(60_000, -.5f)
            assertTrue(raw.evidence.report.contains("1 floor restarts"))
            assertEquals(1, raw.evidence.cellCount)
            val bins = raw.acquisition.binsReport()
            assertTrue(bins, bins.contains("0s:1/1/1/1/1 30s:2/2/2/2/0 60s:1/1/1/1/1"))
            assertTrue(bins, bins.contains("0m:4/4/4/4/2"))
            assertTrue(worker.report, worker.report.contains("4/0/4/0"))
        } finally {
            worker.release()
        }
    }
}
