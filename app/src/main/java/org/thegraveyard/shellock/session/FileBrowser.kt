package org.thegraveyard.shellock.session

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.thegraveyard.shellock.core.EntryKind
import org.thegraveyard.shellock.core.FilesException
import org.thegraveyard.shellock.core.RemoteEntry
import org.thegraveyard.shellock.core.RemoteFiles
import org.thegraveyard.shellock.core.SessionEvent
import org.thegraveyard.shellock.data.Connection
import org.thegraveyard.shellock.data.Protocol

/** What a [FilesException] says, for the user. */
val FilesException.text: String
    get() = when (this) {
        is FilesException.NotFound -> detail
        is FilesException.PermissionDenied -> detail
        is FilesException.Exists -> detail
        is FilesException.ConnectionLost -> detail.ifEmpty { "The connection has ended" }
        is FilesException.Unavailable -> detail
        is FilesException.Local -> detail
        is FilesException.Cancelled -> "Cancelled"
        is FilesException.Other -> detail
    }.replaceFirstChar(Char::uppercase)

/** Folders first, then by name as people read it. */
fun List<RemoteEntry>.sortedForBrowsing() =
    sortedWith(compareBy<RemoteEntry> { it.kind != EntryKind.FOLDER }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.name })

/** `folder/name`, without doubling the slash. */
fun remotePath(folder: String, name: String) = if (folder.endsWith("/")) "$folder$name" else "$folder/$name"

/** The folder that holds [path]; null for the root. */
fun parentFolder(path: String): String? {
    val trimmed = path.trimEnd('/')
    if (trimmed.isEmpty()) return null
    val index = trimmed.lastIndexOf('/')
    return when {
        index > 0 -> trimmed.substring(0, index)
        index == 0 -> "/"
        else -> null
    }
}

/** [name], or `name (1).ext` and so on if that is taken. */
fun freeName(name: String, taken: Set<String>): String {
    if (name !in taken) return name
    val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
    val (stem, extension) = name.substring(0, dot) to name.substring(dot)
    return generateSequence(1) { it + 1 }.map { "$stem ($it)$extension" }.first { it !in taken }
}

/**
 * Remote files of a connection: SFTP on an SSH terminal session's connection, or on a login of
 * its own, which goes through the connect screen first. Main thread only.
 */
class FileBrowser(
    connection: Connection,
    /** The SSH session whose connection it uses; none for a login of its own. */
    terminal: TerminalSession?,
    private val scope: CoroutineScope,
    onEvent: (ConnectionAttempt, SessionEvent) -> Unit,
    /** Where to start, if not in the home folder. */
    private val startIn: String? = null,
) : ConnectionAttempt(UUID.randomUUID().toString(), connection.title, connection, scope, onEvent) {
    override val steps get() = Protocol.SSH.steps

    var terminal by mutableStateOf(terminal)
        private set

    var files by mutableStateOf<RemoteFiles?>(null)
        private set

    /** The folder being shown. Null until known. */
    var folder by mutableStateOf<String?>(null)
        private set

    var entries by mutableStateOf<List<RemoteEntry>>(emptyList())
        private set

    var loading by mutableStateOf(false)
        private set

    /** Why the folder or the last change failed. */
    var problem by mutableStateOf<String?>(null)

    /** Folders being listed for a download, before any of their files is queued. */
    class Listing(
        /** The folder, or null for several. */
        val name: String?,
        val folders: Int,
    ) {
        /** Found so far; counted while listing, off the main thread. */
        var files by mutableIntStateOf(0)

        /** Folders that could not be read, and are left out. */
        var skipped = 0

        /** Files and folders whose names are not UTF-8, which Shellock cannot use, left out too. */
        var unusable = 0
        val cancelled = AtomicBoolean()
    }

    var listing by mutableStateOf<Listing?>(null)

    /** What to upload once the user has said what to do with names that are taken. */
    class PendingUpload(val sources: List<UploadSource>, val taken: Set<String>)

    var pendingUpload by mutableStateOf<PendingUpload?>(null)

    /** How much work is queuing transfers for it, which it stays for. Main thread only. */
    internal var queueing = 0

    var showHidden by mutableStateOf(false)

    /** Whether its screen shows it. Without that and without transfers it ends. */
    var onScreen = true

    /** Files shared by another app, to upload in the folder that the user picks. */
    var shared by mutableStateOf<List<UploadSource>?>(null)

    /** Gives up the shared files that were not uploaded. */
    fun dropShared() {
        shared?.forEach { it.file.release() }
        shared = null
    }

    val shown get() = entries.filter { showHidden || !it.name.startsWith(".") }.sortedForBrowsing()

    /** For a browser without a terminal session: once logged in. */
    override fun handle(event: SessionEvent) {
        super.handle(event)
        val core = core
        if (event is SessionEvent.Connected && core != null) {
            scope.launch {
                start { core.files() }
            }
        }
    }

    /** Uses the connection of [terminal], which must be an SSH session. */
    fun startOnTerminal() {
        val session = terminal?.core ?: return fail("The session has ended")
        begin()
        established = true
        state = SessionState.Connected
        scope.launch { start { session.files() } }
    }

    /** No longer uses a terminal session, before logging in itself. */
    fun detachFromTerminal() {
        terminal = null
    }

    private suspend fun start(open: () -> RemoteFiles) {
        loading = true
        try {
            val opened = withContext(Dispatchers.IO) { open() }
            files?.close()
            files = opened
            // The last folder shown, unless it is gone by now.
            val last = startIn?.let { folder ->
                try {
                    folder to withContext(Dispatchers.IO) { opened.list(folder) }
                } catch (e: FilesException) {
                    if (e !is FilesException.NotFound && e !is FilesException.PermissionDenied) throw e
                    null
                }
            }
            if (last != null) {
                loading = false
                folder = last.first
                entries = last.second
            } else {
                show(withContext(Dispatchers.IO) { opened.home() })
            }
        } catch (e: FilesException) {
            loading = false
            lost(e)
        }
    }

    private fun lost(e: FilesException) {
        problem = e.text
        if (e is FilesException.ConnectionLost || e is FilesException.Unavailable) {
            state = SessionState.Closed(null, e.text)
            files = null
            // Its own login would stay open otherwise, unseen, until Reconnect starts another.
            if (terminal == null) abandon()
        }
    }

    /** Runs [work] with the files, telling the user if it fails. Returns null then. */
    suspend fun <T> using(work: (RemoteFiles) -> T): T? {
        val files = files ?: return null
        return try {
            withContext(Dispatchers.IO) { work(files) }
        } catch (e: FilesException) {
            lost(e)
            null
        }
    }

    /** Shows [path]; stays where it was if that cannot be listed. */
    suspend fun show(path: String) {
        loading = true
        val listed = using { it.list(path) }
        loading = false
        if (listed != null) {
            folder = path
            entries = listed
            problem = null
        }
    }

    suspend fun refresh() {
        folder?.let { show(it) }
    }

    suspend fun createFolder(name: String) {
        val folder = folder ?: return
        if (using { it.createDir(remotePath(folder, name)) } != null) refresh()
    }

    suspend fun rename(entry: RemoteEntry, name: String) {
        val folder = parentFolder(entry.path) ?: return
        if (using { it.rename(entry.path, remotePath(folder, name)) } != null) refresh()
    }

    /** Folders with all they hold; links themselves, never what they lead to. */
    suspend fun delete(entries: List<RemoteEntry>) {
        using { files ->
            entries.forEach { if (it.kind == EntryKind.FOLDER && !it.isLink) files.removeTree(it.path) else files.remove(it.path) }
        }
        refresh()
    }

    override fun dispose() {
        dropShared()
        pendingUpload?.sources?.forEach { it.file.release() }
        pendingUpload = null
        val files = files
        this.files = null
        if (files != null) {
            scope.launch(Dispatchers.IO) {
                files.end()
                files.close()
            }
        }
        super.dispose()
    }
}
