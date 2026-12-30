package dev.datapagan.heatmap

import dev.datapagan.heatmap.tracking.TrackingHealth
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackingDurationsTest {
    @Test
    fun countsReasonSpansAndLongestLossWithoutLifecycleGaps() {
        val health = TrackingHealth()
        health.resume(1000)
        health.observe("PAUSED", "INSUFFICIENT_LIGHT", 1100)
        health.observe("TRACKING", "NONE", 1500)
        health.observe("PAUSED", "INSUFFICIENT_FEATURES", 1600)
        health.observe("PAUSED", "EXCESSIVE_MOTION", 1700)
        health.observe("TRACKING", "NONE", 1800)
        health.observe("INTERRUPTED", "POSE_OR_GEOMETRY", 2000)
        val during = health.durations.summary(3000)
        assertTrue(during, during.contains("Foreground walk: 2.00 s"))
        assertTrue(during, during.contains("Before first usable pose: 0.50 s"))
        assertTrue(during, during.contains("Observed loss time: 1.20 s · longest: 1.00 s"))
        assertTrue(during, during.contains("insufficient features: 0.10 s"))
        assertTrue(during, during.contains("excessive motion: 0.10 s"))
        assertTrue(during, during.contains("pose or geometry: 1.00 s"))
        health.durations.pause(3500)
        health.resume(10000)
        health.observe("PAUSED", "NONE", 10100)
        health.observe("TRACKING", "NONE", 10400)
        health.observe("PAUSED", "NONE", 10500)
        val end = health.durations.summary(10600)
        assertTrue(end, end.contains("Foreground walk: 3.10 s"))
        assertTrue(end, end.contains("Resume initialization: 0.40 s"))
        assertTrue(end, end.contains("Observed loss time: 1.80 s · longest: 1.50 s"))
        assertTrue(end, end.contains("no reason: 0.10 s"))
    }

    @Test
    fun startupWithoutUsablePoseIsNotALossAndPauseFreezesReport() {
        val health = TrackingHealth()
        health.resume(100)
        health.observe("PAUSED", "INSUFFICIENT_LIGHT", 200)
        health.durations.pause(600)
        val report = health.durations.summary(1000)
        assertTrue(report, report.contains("Foreground walk: 0.50 s"))
        assertTrue(report, report.contains("Before first usable pose: 0.50 s (not yet tracked)"))
        assertTrue(report, report.contains("Observed loss time: 0.00 s · longest: 0.00 s"))
    }
}
