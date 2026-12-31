package dev.datapagan.heatmap.capture

import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

private const val AUTHORITY = "test.candidate.documents"
private const val ROOT_ID = "selected:root"

/** A flat golden package behind actual content URIs, with opaque document IDs. */
class CandidateTestProvider : ContentProvider() {
    lateinit var root: File
    var readCount = 0

    override fun onCreate() = true

    private fun files() = requireNotNull(root.listFiles()).sortedBy { it.name }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): MatrixCursor {
        check(DocumentsContract.getTreeDocumentId(uri) == ROOT_ID)
        check(DocumentsContract.getDocumentId(uri) == ROOT_ID)
        check(uri.lastPathSegment == "children")
        return MatrixCursor(
                arrayOf(
                    Document.COLUMN_DOCUMENT_ID,
                    Document.COLUMN_DISPLAY_NAME,
                    Document.COLUMN_MIME_TYPE,
                )
            )
            .apply {
                files().forEachIndexed { index, file ->
                    addRow(arrayOf("doc:$index", file.name, "application/octet-stream"))
                }
            }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        check(mode == "r")
        check(DocumentsContract.getTreeDocumentId(uri) == ROOT_ID)
        val index = DocumentsContract.getDocumentId(uri).removePrefix("doc:").toInt()
        readCount++
        return ParcelFileDescriptor.open(files()[index], ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri) = "application/octet-stream"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Read only")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        error("Read only")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = error("Read only")
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DocumentCandidateTreeTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun selectedTreeReadsGoldenAndNeverWritesToProvider() {
        val (source, root) = candidateFixture(folder)
        val provider =
            Robolectric.buildContentProvider(CandidateTestProvider::class.java)
                .create(AUTHORITY)
                .get()
        provider.root = root
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val tree =
            DocumentCandidateTree(
                resolver,
                DocumentsContract.buildTreeDocumentUri(AUTHORITY, ROOT_ID),
            )
        val result = readCandidateTreePlan(source, tree, 0) as CandidatePlanRead.FingerprintChecked
        assertEquals(1, result.plan.walls.size)
        assertTrue(provider.readCount >= 4)
        File(root, "plan.json").appendText(" ")
        assertSame(CandidatePlanRead.Invalid, readCandidateTreePlan(source, tree, 0))
    }
}
