package dev.datapagan.heatmap

import dev.datapagan.heatmap.tracking.ImuKind
import dev.datapagan.heatmap.tracking.ImuProbe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImuProbeTest {
    @Test
    fun countsOnlyActiveRegistrationsAndExcludesPausedTime() {
        var now = 100L
        val callbacks = mutableMapOf<ImuKind, () -> Unit>()
        var registrations = 0
        var cleanups = 0
        val probe =
            ImuProbe({ now }) { kind, delivered ->
                registrations++
                callbacks[kind] = delivered
                ({ cleanups++ })
            }
        assertEquals(0, registrations)
        assertTrue(probe.summary().startsWith("IMU listeners (125 Hz requested)"))
        probe.start()
        probe.start()
        assertEquals(2, registrations)
        val old = callbacks.getValue(ImuKind.ACCEL)
        repeat(125) { old() }
        repeat(6) { callbacks.getValue(ImuKind.GYRO)() }
        now += 1_000
        assertTrue(probe.summary().contains("125 deliveries · 125.0 Hz"))
        assertTrue(probe.summary().contains("6 deliveries · 6.0 Hz"))
        probe.stop()
        probe.stop()
        assertEquals(2, cleanups)
        old()
        now += 50_000
        assertTrue(probe.summary().contains("125 deliveries · 125.0 Hz"))

        probe.start()
        assertEquals(4, registrations)
        old() // A queued callback from the previous registration is not part of this one.
        repeat(125) { callbacks.getValue(ImuKind.ACCEL)() }
        now += 1_000
        probe.stop()
        assertEquals(4, cleanups)
        assertTrue(probe.summary().contains("registered 2 · failed/unavailable 0"))
        assertTrue(probe.summary().contains("250 deliveries · 125.0 Hz"))
    }

    @Test
    fun missingOrThrowingSensorDoesNotPreventTheOtherRegistration() {
        var now = 0L
        var cleanups = 0
        var callback: (() -> Unit)? = null
        var failByThrowing = false
        val probe =
            ImuProbe({ now }) { kind, delivered ->
                when (kind) {
                    ImuKind.ACCEL -> {
                        check(!failByThrowing)
                        null
                    }
                    ImuKind.GYRO -> {
                        callback = delivered
                        ({ cleanups++ })
                    }
                }
            }
        probe.start()
        callback!!()
        now += 1_000
        probe.stop()
        failByThrowing = true
        probe.start()
        callback!!()
        now += 1_000
        probe.stop()
        assertEquals(2, cleanups)
        assertTrue(probe.summary().contains("accel: registered 0 · failed/unavailable 2"))
        assertTrue(probe.summary().contains("gyro: registered 2 · failed/unavailable 0"))
        assertTrue(probe.summary().contains("2 deliveries · 1.0 Hz"))
        assertFalse(probe.summary().contains("NaN"))
    }
}
