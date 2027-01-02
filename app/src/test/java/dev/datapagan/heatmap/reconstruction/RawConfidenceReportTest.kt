package dev.datapagan.heatmap.reconstruction

import dev.datapagan.heatmap.capture.candidateFixture
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RawConfidenceReportTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun sourceReportUsesMatchedDenominatorsAndHandlesNoEmptyPixels() {
        val (root, _) = candidateFixture(folder)
        val report = rawConfidenceReport(root, 0, 5120) {}
        assertEquals(RawConfidenceReplayCounts(1, 0), report.counts)
        assertEquals(1, report.same.pairs)
        assertEquals(0, report.matched.pairs)
        assertEquals(report.matched.empty, report.previous.empty)
        assertTrue(report.text().contains("no empty depth pixels"))
        assertTrue(report.text().contains("Compare only the matched"))
        assertTrue(report.text().contains("No images or coordinates"))
    }

    @Test
    fun matchedEvidenceCannotBeDilutedByInitialHoles() {
        val (root, _) = candidateFixture(folder)
        val payload = File(root, "depth.bin")
        val edgeConfidence = ByteArray(1024) { if (it >= 1000) -1 else 0 }
        fun image(first: Boolean): ByteArray =
            ByteBuffer.allocate(2048)
                .order(ByteOrder.LITTLE_ENDIAN)
                .apply {
                    repeat(1024) { i -> putShort(if ((i >= 1000) == first) 1 else 0) }
                }
                .array() + edgeConfidence
        payload.writeBytes(image(true) + image(false))
        File(root, "depth.csv")
            .appendText("1,120,51,50,,0,RAW,32,32,16,16,15.5,15.5,3072,2048,1024\n")
        val marker = File(root, "complete.json")
        val completion = Json.parseToJsonElement(marker.readText()).jsonObject.toMutableMap()
        completion["depth_count"] = JsonPrimitive(2)
        marker.writeText(JsonObject(completion).toString())
        val report = rawConfidenceReport(root, 0, 6144) {}
        assertEquals(ConfidenceCount(2, 1024, 24), report.same)
        assertEquals(ConfidenceCount(1, 24, 24), report.matched)
        assertEquals(report.matched, report.previous)
        assertTrue(report.text().contains("Matched same-image pairs: Pairs: 1 · 24/24"))
        assertTrue(report.text().contains("Previous-image confidence control: Pairs: 1 · 24/24"))
    }
}
