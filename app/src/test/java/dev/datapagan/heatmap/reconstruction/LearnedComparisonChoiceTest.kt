package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.capture.candidateFixture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LearnedComparisonChoiceTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun decoderLimitsAreWithinTheReplayBudget() {
        val budget = ReplayBudget(20, 6_000_000)
        val limits = learnedPictureLimits(budget)
        assertEquals(1_000_000L, limits.pixels)
        assertEquals(6_000_000, limits.unitBytes)
        assertEquals(6_000_000L, limits.rgbBytes)
    }

    @Test
    fun onlySelectedOrientationsNeedBothModelParts() {
        val (root, _) = candidateFixture(folder)
        val index = prepareColourReplay(root, 0, 20, 100)
        val clip = index.clips.single()
        // The golden clip rotates 90 degrees; another empty landscape clip requires no model.
        val expected = setOf(NetworkPart.UPRIGHT_FIRST, NetworkPart.UPRIGHT_SECOND)
        assertEquals(expected, requiredNetworkParts(index))
        val extra =
            clip.copy(clip = clip.clip.copy(id = 1, rotationDegrees = 0), units = emptyList())
        val mixed =
            ReplayColourIndex(
                index.root,
                index.source,
                index.clips + extra,
                index.selected,
                index.route,
                index.basis,
                index.floorObservations,
                index.exclusions,
                index.sampling,
            )
        assertEquals(expected, requiredNetworkParts(mixed))
    }

    @Test
    fun cancellationBeforeRegistrationAndAfterClearIsSafe() {
        val early = LearnedCancellation()
        var calls = 0
        early.cancel()
        early.register { calls++ }
        early.cancel()
        early.register(null)
        assertEquals(1, calls)
        val late = LearnedCancellation()
        late.register { calls++ }
        late.register(null)
        late.cancel()
        assertEquals(1, calls)
    }

    @Test(timeout = 5000)
    fun clearingHandleWaitsForAnInFlightCancel() {
        val cancellation = LearnedCancellation()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val clearing = CountDownLatch(1)
        val cleared = CountDownLatch(1)
        cancellation.register {
            entered.countDown()
            release.await()
        }
        val cancel = thread { cancellation.cancel() }
        val clear = thread {
            entered.await()
            clearing.countDown()
            cancellation.register(null)
            cleared.countDown()
        }
        try {
            assertTrue(clearing.await(1, TimeUnit.SECONDS))
            assertFalse(cleared.await(50, TimeUnit.MILLISECONDS))
        } finally {
            release.countDown()
            cancel.join()
            clear.join()
        }
        assertEquals(0L, cleared.count)
    }
}
