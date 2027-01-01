package org.thegraveyard.shellock.session

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** One file on this device that a transfer writes or reads. */
interface LocalFile {
    /** Gives up a file that was opened in advance and will not be used after all. */
    fun release() {}

    /** Whether it can be read only once, as a shared file: a failed transfer cannot be retried. */
    val once: Boolean get() = false

    /** A descriptor that the Rust core takes over and closes. Called on a background thread. */
    fun open(): Int

    /** After a download: the file is complete. */
    fun finish() {}

    /** After a download failed: removes what was written. */
    fun discard() {}

    /** For a file opened in another app. */
    val uri: Uri? get() = null
}

/** A file to upload, picked or shared by another app. */
data class UploadSource(val name: String, val size: Long?, val modified: Long?, val file: LocalFile, val folders: List<String> = emptyList())

/** Where downloads go and uploads come from: the Downloads folder, documents, and private copies. */
open class LocalFiles(private val context: Context) {
    private val resolver = context.contentResolver

    /** In the Downloads folder, under `Shellock/` and then [folders]. */
    fun downloads(folders: List<String>, name: String) = object : LocalFile {
        private var item: Uri? = null

        override fun open(): Int {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mimeType(name))
                put(MediaStore.Downloads.RELATIVE_PATH, (listOf(Environment.DIRECTORY_DOWNLOADS, "Shellock") + folders).joinToString("/"))
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: throw FileNotFoundException("The Downloads folder cannot be written")
            item = uri
            return descriptor(uri, "w")
        }

        override fun finish() {
            val uri = item ?: return
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        }

        override fun discard() {
            item?.let { resolver.delete(it, null, null) }
            item = null
        }
    }

    /** A document that the user just created with the system's save dialog. */
    fun document(uri: Uri) = object : LocalFile {
        override fun open() = descriptor(uri, "wt")

        override fun discard() {
            runCatching { DocumentsContract.deleteDocument(resolver, uri) }
        }
    }

    /** A new document in [folders] of a folder that the user picked, creating those as needed. */
    fun inTree(tree: Uri, folders: List<String>, name: String) = object : LocalFile {
        private var created: Uri? = null

        override fun open(): Int {
            // Two transfers at a time: one at a time makes a folder, or the two would make one each.
            val parent = synchronized(treeLock) {
                var parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                for (folder in folders) parent = child(tree, parent, folder) ?: create(parent, Document.MIME_TYPE_DIR, folder)
                parent
            }
            val uri = create(parent, mimeType(name), name)
            created = uri
            return descriptor(uri, "w")
        }

        override fun discard() {
            created?.let { runCatching { DocumentsContract.deleteDocument(resolver, it) } }
            created = null
        }
    }

    /** A private copy to open in another app. */
    open fun forOpening(id: Long, name: String): LocalFile {
        val file = File(File(openFolder(), id.toString()), name)
        return object : LocalFile {
            override fun open(): Int {
                file.parentFile?.mkdirs()
                val mode = ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_WRITE_ONLY
                return ParcelFileDescriptor.open(file, mode).detachFd()
            }

            override fun discard() {
                file.delete()
            }

            override val uri: Uri get() = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        }
    }

    /** Copies made for opening, from earlier runs, which nothing uses any more. */
    fun clearOpened() {
        openFolder().deleteRecursively()
    }

    private fun openFolder() = File(context.cacheDir, "open")

    /** A file another app gave or the user picked, with what can be found out about it. */
    fun source(uri: Uri, folders: List<String> = emptyList()): UploadSource {
        var name: String? = null
        var size: Long? = null
        var modified: Long? = null
        resolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = cursor.getString(it) }
                cursor.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !cursor.isNull(it) }?.let { size = cursor.getLong(it) }
                cursor.getColumnIndex(Document.COLUMN_LAST_MODIFIED).takeIf { it >= 0 && !cursor.isNull(it) }?.let { modified = cursor.getLong(it) / 1000 }
            }
        }
        val fallback = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "file"
        return UploadSource(safeName(name ?: fallback), size, modified, reading(uri), folders)
    }

    /** Opened at once: a shared file can only be read while its app allows it. */
    fun opened(source: UploadSource): UploadSource {
        val fd = source.file.open()
        return source.copy(file = object : LocalFile {
            private var taken = false

            override val once get() = true

            override fun open(): Int {
                check(!taken) { "A shared file can be uploaded once" }
                taken = true
                return fd
            }

            override fun release() {
                if (taken) return
                taken = true
                runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
            }
        })
    }

    /**
     * Opens files that another app shares and hands each to [found], off the main thread as that
     * may mean fetching them. Those that cannot be read are left out.
     */
    suspend fun shared(uris: List<Uri>, found: (UploadSource) -> Unit) = withContext(Dispatchers.IO) {
        for (uri in uris.take(MAX_SHARED)) {
            ensureActive()
            val source = try {
                opened(source(uri))
            } catch (e: Exception) {
                // Such as a file that its app no longer offers.
                continue
            }
            found(source)
        }
    }

    private fun reading(uri: Uri) = object : LocalFile {
        override fun open() = descriptor(uri, "r")
    }

    /** Every file in a folder that the user picked, with the folders that lead to each. */
    fun walk(tree: Uri): Pair<String, List<UploadSource>> {
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val rootName = resolver.query(DocumentsContract.buildDocumentUriUsingTree(tree, rootId), arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "folder"
        val found = mutableListOf<UploadSource>()
        val pending = ArrayDeque(listOf(rootId to listOf(safeName(rootName))))
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        while (pending.isNotEmpty()) {
            val (id, path) = pending.removeFirst()
            resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), columns, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val childId = cursor.getString(0)
                    val name = safeName(cursor.getString(1) ?: continue)
                    if (cursor.getString(2) == Document.MIME_TYPE_DIR) {
                        pending += childId to path + name
                    } else {
                        val size = if (cursor.isNull(3)) null else cursor.getLong(3)
                        val modified = if (cursor.isNull(4)) null else cursor.getLong(4) / 1000
                        found += UploadSource(name, size, modified, reading(DocumentsContract.buildDocumentUriUsingTree(tree, childId)), path)
                    }
                }
            }
        }
        return safeName(rootName) to found
    }

    private fun child(tree: Uri, parent: Uri, name: String): Uri? {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent))
        resolver.query(children, arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE), null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getString(1) == name && cursor.getString(2) == Document.MIME_TYPE_DIR) {
                    return DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0))
                }
            }
        }
        return null
    }

    private fun create(parent: Uri, mimeType: String, name: String) =
        DocumentsContract.createDocument(resolver, parent, mimeType, name) ?: throw FileNotFoundException("$name could not be created")

    private fun descriptor(uri: Uri, mode: String): Int =
        (resolver.openFileDescriptor(uri, mode) ?: throw FileNotFoundException("$uri cannot be opened")).detachFd()

    /**
     * Keeps access to a picked file or folder until [release], also once the screen that picked it
     * is gone, for transfers that open it later.
     */
    fun hold(uri: Uri, write: Boolean) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or (if (write) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
        try {
            resolver.takePersistableUriPermission(uri, flags)
        } catch (_: SecurityException) {
            // Not offered by its app: it works while the screen that picked it lasts.
        }
    }

    /** Gives up what earlier runs held and, having ended, never released. */
    fun releaseAll() {
        for (permission in resolver.persistedUriPermissions) release(permission.uri)
    }

    fun release(uri: Uri) {
        for (permission in resolver.persistedUriPermissions.filter { it.uri == uri }) {
            val flags = (if (permission.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
                (if (permission.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
            runCatching { resolver.releasePersistableUriPermission(uri, flags) }
        }
    }

    companion object {
        private val treeLock = Any()

        /** Each shared file stays open until it is uploaded. */
        const val MAX_SHARED = 500

        fun mimeType(name: String): String =
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

        /** A name that cannot lead into another folder, on either side. */
        fun safeName(name: String): String {
            val cleaned = name.replace('/', '_').replace('\u0000', '_').trim()
            return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "file" else cleaned
        }
    }
}
