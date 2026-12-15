package app.televault.ui

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import app.televault.core.Diagnostics

/** One file found inside a user-picked folder (SAF tree). */
data class PickedFolderFile(
    val uri: Uri,
    val name: String,
    val mimeType: String,
    val sizeBytes: Long,
    /** Subfolder path inside the picked folder ("a/b"), "" at the root. */
    val relativePath: String,
)

data class PickedFolder(
    val name: String,
    val files: List<PickedFolderFile>,
)

/**
 * Walks a Storage Access Framework tree (OpenDocumentTree) recursively,
 * including subfolders. Uses DocumentsContract directly, so no
 * MANAGE_EXTERNAL_STORAGE and no extra dependency: the user grants
 * access to exactly the folder they picked, which is also the
 * Play-policy-safe design for the future local file manager.
 */
object FolderPicker {

    fun walk(context: Context, treeUri: Uri): PickedFolder? {
        val resolver = context.contentResolver
        val rootId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (e: Exception) {
            Diagnostics.log("folder-upload", "bad tree uri: ${e.message}")
            return null
        }
        val rootUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId)
        val rootName = queryDisplayName(context, rootUri) ?: "Uploaded folder"
        val files = ArrayList<PickedFolderFile>()
        walkChildren(
            context, treeUri, rootId, "", files, depth = 0,
            visited = HashSet(),
        )
        Diagnostics.log(
            "folder-upload",
            "picked folder '$rootName': ${files.size} file(s) including subfolders",
        )
        return PickedFolder(rootName, files)
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? =
        try {
            context.contentResolver.query(
                uri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null, null, null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (e: Exception) {
            null
        }

    private fun walkChildren(
        context: Context,
        treeUri: Uri,
        parentDocumentId: String,
        relativePath: String,
        out: MutableList<PickedFolderFile>,
        depth: Int,
        visited: MutableSet<String>,
    ) {
        if (depth > 32) return // symlink/loop guard; real folders are shallower
        // A provider can expose the same document id again below
        // itself (link-like entries); visit each folder once.
        if (!visited.add(parentDocumentId)) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri, parentDocumentId,
        )
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        try {
            context.contentResolver.query(childrenUri, projection, null, null, null)
                ?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val documentId = cursor.getString(0) ?: continue
                        val name = cursor.getString(1) ?: continue
                        val mime = cursor.getString(2) ?: "application/octet-stream"
                        val size = if (cursor.isNull(3)) 0L else cursor.getLong(3)
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            val childPath = if (relativePath.isEmpty()) {
                                name
                            } else {
                                "$relativePath/$name"
                            }
                            walkChildren(
                                context, treeUri, documentId, childPath,
                                out, depth + 1, visited,
                            )
                        } else {
                            out += PickedFolderFile(
                                uri = DocumentsContract.buildDocumentUriUsingTree(
                                    treeUri, documentId,
                                ),
                                name = name,
                                mimeType = mime,
                                sizeBytes = size,
                                relativePath = relativePath,
                            )
                        }
                    }
                }
        } catch (e: Exception) {
            Diagnostics.log(
                "folder-upload",
                "could not list '$relativePath': ${e.message}",
            )
        }
    }
}
