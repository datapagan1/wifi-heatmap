package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.capture.DEPTH_HEADER
import dev.datapagan.heatmap.capture.VIDEO_HEADER
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ComparisonSegmentsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun discoversSeparateInputsWithoutAssumingRegisteredGeometry() {
        val root = folder.newFolder()
        File(root, "depth.csv")
            .writeText(
                DEPTH_HEADER +
                    "0,110,50,49,,2,RAW,2,2,1,1,1,1,0,8,4\n" +
                    "1,120,51,50,,3,SMOOTHED,2,2,1,1,1,1,12,8,0\n" +
                    "2,130,52,51,2,4,SMOOTHED,2,2,1,1,1,1,20,8,0\n" +
                    "3,140,53,52,3,7,SMOOTHED,2,2,1,1,1,1,28,8,0\n"
            )
        File(root, "video.csv")
            .writeText(
                VIDEO_HEADER +
                    "0,0,110,50,2,0,45,true,2.0,2.0,1.0,0.5,0,4\n" +
                    "1,0,120,51,3,,46,false,2.0,2.0,1.0,0.5,4,4\n" +
                    "2,1,130,52,5,2,47,true,2.0,2.0,1.0,0.5,8,4\n"
            )
        assertEquals(
            listOf(
                ComparisonSegment(
                    2,
                    setOf(
                        ComparisonMethod.RAW_CONFIDENCE_DIAGNOSTIC,
                        ComparisonMethod.LEARNED_DEPTH,
                    ),
                ),
                ComparisonSegment(4, setOf(ComparisonMethod.MEASURED_DEPTH)),
                ComparisonSegment(5, setOf(ComparisonMethod.LEARNED_DEPTH)),
                ComparisonSegment(7, setOf(ComparisonMethod.MEASURED_DEPTH)),
            ),
            comparisonSegments(root, 4) {},
        )
        assertThrows(IllegalArgumentException::class.java) { comparisonSegments(root, 3) {} }
        assertThrows(InterruptedException::class.java) {
            comparisonSegments(root, 4) { throw InterruptedException() }
        }
        File(root, "video.csv").delete()
        assertEquals(
            listOf(
                ComparisonSegment(2, setOf(ComparisonMethod.RAW_CONFIDENCE_DIAGNOSTIC)),
                ComparisonSegment(4, setOf(ComparisonMethod.MEASURED_DEPTH)),
                ComparisonSegment(7, setOf(ComparisonMethod.MEASURED_DEPTH)),
            ),
            comparisonSegments(root, 3) {},
        )
    }
}
