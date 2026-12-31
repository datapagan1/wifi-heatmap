package dev.datapagan.heatmap.capture

import android.provider.DocumentsContract
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import dev.datapagan.heatmap.PageColumn
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CoveragePreviewUiTest {
    @get:Rule val ui = createComposeRule()
    @get:Rule val folder = TemporaryFolder()

    private fun bytes(name: String) =
        requireNotNull(javaClass.getResourceAsStream("/coverage-v2/$name")).use { it.readBytes() }

    private fun checked(): ReadCoveragePackage {
        val (source, _) = candidateFixture(folder)
        val tree = CoverageFixtureTree(bytes(COVERAGE_HEADER), bytes(COVERAGE_ROWS))
        return readCoveragePackage(source, tree, null, 4)
    }

    @Test
    fun recoveredSourceShowsSeparateGlobalAndBandCountsWithoutAcceptance() {
        val result = checked().copy(sourceIndex = CandidateSourceIndex.RECOVERED_UNVERIFIED)
        ui.setContent { MaterialTheme { PageColumn { CoverageSummary(result) } } }
        ui.onNodeWithText("Reported observations, not a confirmed map").assertIsDisplayed()
        ui.onNodeWithText("Recovered source: selected indices are unverified.")
            .performScrollTo()
            .assertIsDisplayed()
        ui.onNodeWithText("Surface only: 8 · free only: 212").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Conflicting: 72 · unknown: 1756").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Band 4 · anchor Y 0.00–0.50 m · cells")
            .performScrollTo()
            .assertIsDisplayed()
        ui.onNodeWithText("Surface only: 0 · free only: 36").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Conflicting: 16 · unknown: 204").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Unknown is not free space.", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        ui.onNodeWithText("Apply").assertDoesNotExist()
        ui.onNodeWithText("Save").assertDoesNotExist()
    }

    @Test
    fun editingBandDoesNotStartVerificationUntilRequested() {
        val result = checked()
        var requested = -1
        ui.setContent {
            MaterialTheme { PageColumn { CoverageBandPicker(result) { requested = it } } }
        }
        val verify = ui.onNodeWithText("Verify selected band")
        verify.assertIsNotEnabled()
        val field = ui.onNode(hasSetTextAction())
        field.performTextReplacement("8")
        verify.assertIsNotEnabled()
        field.performTextReplacement("5")
        ui.runOnIdle { assertEquals(-1, requested) }
        verify.performClick()
        ui.runOnIdle { assertEquals(5, requested) }
    }

    @Test
    fun restoresSelectedBandButRechecksProviderBytes() {
        val (source, _) = candidateFixture(folder)
        val root = folder.newFolder("coverage")
        File(root, COVERAGE_HEADER).writeBytes(bytes(COVERAGE_HEADER))
        val rows = File(root, COVERAGE_ROWS)
        rows.writeBytes(bytes(COVERAGE_ROWS))
        val authority = "test.coverage.documents"
        val provider =
            Robolectric.buildContentProvider(CandidateTestProvider::class.java)
                .create(authority)
                .get()
        provider.root = root
        val uri = DocumentsContract.buildTreeDocumentUri(authority, "selected:root")
        val restoration = StateRestorationTester(ui)
        restoration.setContent {
            MaterialTheme { CoveragePreviewPage(source, uri) {} }
        }
        awaitText("Band 0 ·")
        ui.onNode(hasSetTextAction()).performScrollTo().performTextReplacement("4")
        ui.onNodeWithText("Verify selected band").performScrollTo().performClick()
        awaitText("Band 4 · anchor Y 0.00–0.50 m · cells")
        restoration.emulateSavedInstanceStateRestore()
        awaitText("Band 4 · anchor Y 0.00–0.50 m · cells")
        ui.onNodeWithText("Surface only: 0 · free only: 36").performScrollTo().assertIsDisplayed()

        // Saved state contains the selection, not the previously verified summary.
        rows.appendText(" ")
        restoration.emulateSavedInstanceStateRestore()
        awaitText("Could not verify this coverage package. No changes were made.")
        ui.onNodeWithText("Band 4 ·", substring = true).assertDoesNotExist()
    }

    private fun awaitText(text: String) {
        ui.waitUntil(15000) {
            ui.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
