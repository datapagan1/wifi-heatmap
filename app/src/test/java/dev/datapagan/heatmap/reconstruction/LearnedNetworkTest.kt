package dev.datapagan.heatmap.reconstruction

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LearnedNetworkTest {
    private fun at(x: Float) =
        ColourPicture(
            1,
            1,
            byteArrayOf(0, 0, 0),
            floatArrayOf(1f, 1f, 0f, 0f),
            floatArrayOf(1f, 0f, 0f, -x, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f),
        )

    @Test
    fun centreUndoesThePose() {
        // A quarter turn about y, standing at 1, 2, 3.
        val pose = floatArrayOf(0f, 0f, 1f, -3f, 0f, 1f, 0f, -2f, -1f, 0f, 0f, 1f)
        assertArrayEquals(doubleArrayOf(1.0, 2.0, 3.0), pose.centre(), 1e-9)
    }

    @Test
    fun groupsStayInsideAStretchAndGetRealSizes() {
        val seen = mutableListOf<Int>()
        // Stretches of 5, 1 and 3 pictures, 1 m apart.
        val stretches = listOf(0, 0, 0, 0, 0, 1, 2, 2, 2)
        val result =
            learnedDepth(List(9) { at(it.toFloat()) }, learnedGroups(stretches, 4, 2)) { part ->
                seen += part.size
                val size = seen.size + 1.0 // Every run has another unknown size.
                NetworkDepth(
                    part.map { floatArrayOf((2 * size).toFloat()) },
                    part.map { p -> p.anchorToCamera.centre().map { it * size }.toDoubleArray() },
                )
            }
        assertEquals(listOf(4, 4, 3), seen)
        for ((i, depth) in result.depths.withIndex()) {
            if (i == 5) assertNull(depth) // Alone, so nothing gives it a size.
            else assertEquals(2000, requireNotNull(depth).single().toInt())
        }
    }
}
