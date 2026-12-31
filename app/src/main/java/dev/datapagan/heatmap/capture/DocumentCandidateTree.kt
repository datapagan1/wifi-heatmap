package dev.datapagan.heatmap.capture

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.InputStream

/** No persisted permission, guessed filesystem path or whole-package copy is required. */
internal class DocumentCandidateTree(
    private val resolver: ContentResolver,
    private val tree: Uri,
) : CandidateTree {
    init {
        require(tree.scheme == ContentResolver.SCHEME_CONTENT && DocumentsContract.isTreeUri(tree))
    }

    override val rootId: String = DocumentsContract.getTreeDocumentId(tree)

    override fun children(parent: String, visit: (CandidateDocument) -> Unit) {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
        val columns =
            arrayOf(
                Document.COLUMN_DOCUMENT_ID,
                Document.COLUMN_DISPLAY_NAME,
                Document.COLUMN_MIME_TYPE,
            )
        requireNotNull(resolver.query(uri, columns, null, null, null)).use { cursor ->
            val id = cursor.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
            val name = cursor.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
            val mime = cursor.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
            while (cursor.moveToNext()) {
                val document =
                    CandidateDocument(
                        requireNotNull(cursor.getString(id)),
                        requireNotNull(cursor.getString(name)),
                        requireNotNull(cursor.getString(mime)) == Document.MIME_TYPE_DIR,
                    )
                visit(document)
            }
        }
    }

    override fun open(id: String): InputStream =
        requireNotNull(
            resolver.openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, id))
        )
}
