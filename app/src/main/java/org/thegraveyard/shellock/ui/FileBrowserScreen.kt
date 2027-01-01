package org.thegraveyard.shellock.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import kotlinx.coroutines.launch
import org.thegraveyard.shellock.R
import org.thegraveyard.shellock.core.EntryKind
import org.thegraveyard.shellock.core.RemoteEntry
import org.thegraveyard.shellock.session.Direction
import org.thegraveyard.shellock.session.FileBrowser
import org.thegraveyard.shellock.session.LocalFiles
import org.thegraveyard.shellock.session.SessionManager
import org.thegraveyard.shellock.session.SessionManager.Conflict
import org.thegraveyard.shellock.session.SessionManager.Destination
import org.thegraveyard.shellock.session.TransferItem
import org.thegraveyard.shellock.session.TransferQueue
import org.thegraveyard.shellock.session.TransferState
import org.thegraveyard.shellock.session.UploadSource

/** `rwxr-xr-x`, with `d` in front for a folder. */
fun permissionText(bits: UInt?, folder: Boolean): String? {
    bits ?: return null
    val text = (8 downTo 0).joinToString("") { bit ->
        if (bits.toInt() and (1 shl bit) == 0) "-" else "rwx"[2 - bit % 3].toString()
    }
    return (if (folder) "d" else "-") + text
}

private fun sizeText(context: Context, bytes: Long) = Formatter.formatShortFileSize(context, bytes)

private fun dateText(context: Context, seconds: Long?): String? {
    seconds ?: return null
    val flags = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH or DateUtils.FORMAT_SHOW_TIME
    return DateUtils.formatDateTime(context, seconds * 1000, flags)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileBrowserScreen(id: String, navigation: NavHostController, lifecycle: Lifecycle) {
    val manager = LocalContainer.current.sessions
    val browsers by manager.browsers.collectAsStateWithLifecycle()
    val browser = browsers.find { it.id == id }
    if (browser == null) {
        LaunchedEffect(Unit) { navigation.popBackStack() }
        return
    }
    // However its screen goes: Back, or a jump elsewhere.
    DisposableEffect(browser, lifecycle) {
        manager.showBrowser(browser)
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_DESTROY) manager.leaveBrowser(browser) }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    if (!browser.established) {
        BackHandler { navigation.popBackStack() }
        ConnectScreen(
            browser,
            onClose = { navigation.popBackStack() },
            onRetry = { manager.reconnectBrowser(browser) },
            onNavigate = { navigation.navigate(it) },
        )
        return
    }
    Browser(browser, manager, navigation)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Browser(browser: FileBrowser, manager: SessionManager, navigation: NavHostController) {
    val context = LocalContext.current
    val messages = LocalMessages.current
    val scope = rememberCoroutineScope()
    val selection = remember(browser) { mutableStateListOf<RemoteEntry>() }
    /** Folders to go back to, the latest last. */
    val history = remember(browser) { mutableStateListOf<String>() }
    var details by remember { mutableStateOf<RemoteEntry?>(null) }
    var naming by remember { mutableStateOf<Naming?>(null) }
    var deleting by remember { mutableStateOf<List<RemoteEntry>?>(null) }
    var showTransfers by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var uploadMenu by remember { mutableStateOf(false) }
    /** What "Save as…" for a file or "Save in a folder…" is for. */
    var saving by remember { mutableStateOf<List<RemoteEntry>>(emptyList()) }

    fun open(path: String, keep: Boolean = true) {
        val from = browser.folder
        scope.launch {
            browser.show(path)
            if (keep && from != null && browser.folder == path && from != path) history += from
        }
        selection.clear()
    }

    // Queuing goes on when the screen is left: the manager runs it.
    fun download(entries: List<RemoteEntry>, destination: Destination) {
        selection.clear()
        manager.queue(browser) {
            val queued = manager.download(browser, entries, destination)
            if (queued && destination == Destination.Downloads && browser.problem == null) browser.problem = "Downloading to Downloads/Shellock"
        }
    }

    fun upload(sources: List<UploadSource>) {
        if (sources.isNotEmpty()) manager.queue(browser) { manager.offer(browser, sources) }
    }

    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) manager.queue(browser) { manager.offer(browser, manager.filesToUpload(uris, openNow = false)) }
    }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) manager.queue(browser) { manager.offer(browser, manager.folderToUpload(uri)) }
    }
    val saveFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        if (uri != null) download(saving, Destination.Document(uri))
    }
    val saveInFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) download(saving, Destination.Tree(uri))
    }

    fun saveAs(entries: List<RemoteEntry>) {
        saving = entries
        val single = entries.singleOrNull()
        if (single != null && single.kind == EntryKind.FILE) saveFile.launch(LocalFiles.safeName(single.name)) else saveInFolder.launch(null)
    }

    LaunchedEffect(manager) {
        manager.toOpen.collect { item -> openElsewhere(context, item)?.let { messages.showSnackbar(it) } }
    }
    LaunchedEffect(browser.problem) {
        browser.problem?.let {
            messages.showSnackbar(it)
            browser.problem = null
        }
    }

    BackHandler {
        when {
            selection.isNotEmpty() -> selection.clear()
            history.isNotEmpty() -> open(history.removeAt(history.lastIndex), keep = false)
            else -> navigation.popBackStack()
        }
    }

    val transfers = manager.transfers.items.filter { it.owner === browser }
    val closed = browser.isClosed
    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    title = {
                        Text(
                            if (selection.isEmpty()) browser.title else "${selection.size} selected",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    navigationIcon = {
                        if (selection.isEmpty()) {
                            IconButton({ navigation.popBackStack() }) { AppIcon(R.drawable.ic_back, "Back") }
                        } else {
                            IconButton({ selection.clear() }) { AppIcon(R.drawable.ic_close, "Clear the selection") }
                        }
                    },
                    actions = {
                        if (selection.isNotEmpty()) {
                            IconButton({ download(selection.toList(), Destination.Downloads) }) { AppIcon(R.drawable.ic_download, "Download") }
                            IconButton({ deleting = selection.toList() }) { AppIcon(R.drawable.ic_delete, "Delete") }
                        }
                        IconButton({ menu = true }) { AppIcon(R.drawable.ic_more, "More") }
                        DropdownMenu(menu, { menu = false }) {
                            if (selection.isNotEmpty()) {
                                DropdownMenuItem({ Text("Save in a folder…") }, {
                                    menu = false
                                    saveAs(selection.toList())
                                    selection.clear()
                                })
                                DropdownMenuItem({ Text("Select all") }, {
                                    menu = false
                                    selection.clear()
                                    selection += browser.shown.filter { it.exactName }
                                })
                            } else {
                                // Also while choosing a folder for files that another app shared.
                                if (!closed && browser.folder != null) {
                                    DropdownMenuItem({ Text("New folder") }, {
                                        menu = false
                                        naming = Naming.NewFolder
                                    })
                                }
                                DropdownMenuItem(
                                    { Text("Show hidden files") },
                                    { browser.showHidden = !browser.showHidden },
                                    trailingIcon = { Checkbox(browser.showHidden, null) },
                                )
                                DropdownMenuItem({ Text("Refresh") }, {
                                    menu = false
                                    scope.launch { browser.refresh() }
                                })
                                if (transfers.isNotEmpty()) {
                                    DropdownMenuItem({ Text("Transfers") }, {
                                        menu = false
                                        showTransfers = true
                                    })
                                }
                            }
                        }
                    },
                )
                Breadcrumbs(browser.folder) { open(it) }
            }
        },
        snackbarHost = { SnackbarHost(messages) },
        floatingActionButton = {
            if (selection.isEmpty() && !closed && browser.folder != null && browser.shared == null) {
                Box {
                    ExtendedFloatingActionButton(
                        text = { Text("Upload") },
                        icon = { AppIcon(R.drawable.ic_upload, "Upload") },
                        onClick = { uploadMenu = true },
                    )
                    DropdownMenu(uploadMenu, { uploadMenu = false }) {
                        DropdownMenuItem({ Text("Upload files") }, {
                            uploadMenu = false
                            pickFiles.launch(arrayOf("*/*"))
                        }, leadingIcon = { AppIcon(R.drawable.ic_file, null) })
                        DropdownMenuItem({ Text("Upload a folder") }, {
                            uploadMenu = false
                            pickFolder.launch(null)
                        }, leadingIcon = { AppIcon(R.drawable.ic_folder, null) })
                    }
                }
            }
        },
        bottomBar = {
            Column {
                val shared = browser.shared
                if (shared != null) {
                    SharedBar(
                        shared.size,
                        enabled = browser.folder != null && !closed,
                        onUpload = {
                            browser.shared = null
                            upload(shared)
                        },
                        onCancel = { browser.dropShared() },
                    )
                }
                browser.listing?.let { ListingStrip(it) }
                if (transfers.isNotEmpty()) TransfersStrip(transfers) { showTransfers = true }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (closed) {
                Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.errorContainer) {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text((browser.state as? org.thegraveyard.shellock.session.SessionState.Closed)?.detail?.ifEmpty { null } ?: "Disconnected", Modifier.weight(1f))
                        TextButton({ manager.reconnectBrowser(browser) }) { Text("Reconnect") }
                    }
                }
            }
            PullToRefreshBox(browser.loading, { scope.launch { browser.refresh() } }, Modifier.weight(1f)) {
                val shown = browser.shown
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 96.dp)) {
                    if (shown.isEmpty() && !browser.loading && browser.folder != null) {
                        item { EmptyState("Nothing here", if (browser.showHidden || browser.entries.isEmpty()) "This folder is empty." else "Only hidden files, which the menu can show.") }
                    }
                    items(shown, { it.path }) { entry ->
                        val selected = entry in selection
                        EntryRow(
                            entry,
                            selected,
                            onClick = {
                                when {
                                    !entry.exactName -> scope.launch { messages.showSnackbar(UNUSABLE_NAME) }
                                    selection.isNotEmpty() -> if (selected) selection.remove(entry) else selection += entry
                                    entry.kind == EntryKind.FOLDER -> open(entry.path)
                                    else -> details = entry
                                }
                            },
                            onLongClick = {
                                when {
                                    !entry.exactName -> scope.launch { messages.showSnackbar(UNUSABLE_NAME) }
                                    selected -> selection.remove(entry)
                                    else -> selection += entry
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    details?.let { entry ->
        EntrySheet(
            entry,
            onDismiss = { details = null },
            onOpen = { download(listOf(entry), Destination.Open) },
            onDownload = { download(listOf(entry), Destination.Downloads) },
            onSaveAs = { saveAs(listOf(entry)) },
            onRename = { naming = Naming.Rename(entry) },
            onDelete = { deleting = listOf(entry) },
        )
    }
    naming?.let { current ->
        NameDialog(
            title = if (current is Naming.Rename) "Rename" else "New folder",
            initial = (current as? Naming.Rename)?.entry?.name.orEmpty(),
            taken = browser.entries.map { it.name }.toSet() - setOfNotNull((current as? Naming.Rename)?.entry?.name),
            onDismiss = { naming = null },
        ) { name ->
            naming = null
            scope.launch {
                when (current) {
                    is Naming.Rename -> browser.rename(current.entry, name)
                    Naming.NewFolder -> browser.createFolder(name)
                }
            }
        }
    }
    deleting?.let { entries ->
        val single = entries.singleOrNull()
        val folders = entries.any { it.kind == EntryKind.FOLDER && !it.isLink }
        ConfirmDialog(
            title = if (single != null) "Delete ${single.name}?" else "Delete ${entries.size} items?",
            text = listOfNotNull(
                "This cannot be undone.",
                "Folders are deleted with everything in them.".takeIf { folders },
            ).joinToString(" "),
            action = "Delete",
            onDismiss = { deleting = null },
        ) {
            selection.clear()
            scope.launch { browser.delete(entries) }
        }
    }
    browser.pendingUpload?.let { upload ->
        ConflictDialog(
            upload.taken,
            onDismiss = {
                browser.pendingUpload = null
                // Shared files stay open only until they are uploaded or given up.
                upload.sources.forEach { it.file.release() }
            },
        ) { choice ->
            browser.pendingUpload = null
            manager.queue(browser) { manager.upload(browser, upload.sources, choice) }
        }
    }
    // Closes by itself once Clear finished leaves nothing.
    if (showTransfers && transfers.isEmpty()) showTransfers = false
    if (showTransfers) TransfersSheet(manager.transfers, transfers) { showTransfers = false }
}

/** Opens a downloaded copy in another app. Returns what to tell the user if that failed. */
private fun openElsewhere(context: Context, item: TransferItem): String? {
    val uri = item.local.uri ?: return null
    val view = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, LocalFiles.mimeType(item.name))
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    return try {
        context.startActivity(Intent.createChooser(view, item.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        null
    } catch (_: ActivityNotFoundException) {
        "No app can open ${item.name}"
    }
}

private sealed interface Naming {
    data object NewFolder : Naming

    data class Rename(val entry: RemoteEntry) : Naming
}

@Composable
private fun Breadcrumbs(folder: String?, onOpen: (String) -> Unit) {
    folder ?: return
    val parts = folder.trim('/').split('/').filter { it.isNotEmpty() }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState(), reverseScrolling = true).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton({ onOpen("/") }) { Text("/") }
        parts.forEachIndexed { index, part ->
            if (index > 0) Text("/", color = MaterialTheme.colorScheme.onSurfaceVariant)
            val path = "/" + parts.take(index + 1).joinToString("/")
            TextButton({ onOpen(path) }, enabled = index < parts.lastIndex) {
                Text(part, maxLines = 1)
            }
        }
    }
    HorizontalDivider()
}

/** For a name that is not UTF-8, which Shellock only shows. */
private const val UNUSABLE_NAME = "This name is not UTF-8, so Shellock cannot use it"

@Composable
private fun EntryRow(entry: RemoteEntry, selected: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    val context = LocalContext.current
    val folder = entry.kind == EntryKind.FOLDER
    val details = listOfNotNull(
        "name not UTF-8".takeUnless { entry.exactName },
        if (folder || entry.kind == EntryKind.OTHER) null else sizeText(context, entry.size.toLong()),
        dateText(context, entry.modified),
        "link".takeIf { entry.isLink },
    ).joinToString(" · ")
    ListItem(
        headlineContent = {
            Text(
                entry.name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = if (entry.exactName) androidx.compose.ui.graphics.Color.Unspecified else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        supportingContent = if (details.isEmpty()) null else ({ Text(details) }),
        leadingContent = {
            Box {
                AppIcon(if (folder) R.drawable.ic_folder else R.drawable.ic_file, null)
                if (entry.isLink) {
                    Icon(
                        androidx.compose.ui.res.painterResource(R.drawable.ic_link),
                        null,
                        Modifier.size(12.dp).align(Alignment.BottomEnd).background(MaterialTheme.colorScheme.surface),
                    )
                }
            }
        },
        colors = if (selected) ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.secondaryContainer) else ListItemDefaults.colors(),
        modifier = Modifier
            .semantics {
                this.selected = selected
                contentDescription = listOf(entry.name, if (folder) "folder" else "file", details).filter { it.isNotEmpty() }.joinToString(", ")
            }
            .combinedClickable(
                onClickLabel = if (folder) "Open" else "Show actions",
                onLongClickLabel = if (selected) "Deselect" else "Select",
                onLongClick = onLongClick,
                onClick = onClick,
            ),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EntrySheet(
    entry: RemoteEntry,
    onDismiss: () -> Unit,
    onOpen: () -> Unit,
    onDownload: () -> Unit,
    onSaveAs: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    @Composable
    fun action(text: String, run: () -> Unit) = Box(Modifier.padding(horizontal = 16.dp)) {
        LinkRow(text, null) {
            onDismiss()
            run()
        }
    }
    ModalBottomSheet(onDismiss) {
        Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding()) {
            Text(entry.name, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.titleMedium)
            val facts = listOfNotNull(
                sizeText(context, entry.size.toLong()).takeIf { entry.kind == EntryKind.FILE },
                dateText(context, entry.modified),
                permissionText(entry.permissions, entry.kind == EntryKind.FOLDER),
            )
            Hint(facts.joinToString(" · "), Modifier.padding(horizontal = 16.dp))
            Hint(entry.path, Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            if (entry.kind == EntryKind.FILE) {
                action("Open", onOpen)
                action("Download", onDownload)
                action("Save as…", onSaveAs)
            }
            action("Rename", onRename)
            action("Delete", onDelete)
            Spacer(Modifier.size(16.dp))
        }
    }
}

@Composable
private fun NameDialog(title: String, initial: String, taken: Set<String>, onDismiss: () -> Unit, onDone: (String) -> Unit) {
    // The name without its extension is selected, so that typing replaces it.
    var field by remember {
        val end = initial.lastIndexOf('.').takeIf { it > 0 } ?: initial.length
        mutableStateOf(TextFieldValue(initial, TextRange(0, end)))
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val trimmed = field.text.trim()
    val problem = when {
        trimmed.isEmpty() -> null
        '/' in trimmed -> "A name cannot contain /"
        trimmed == "." || trimmed == ".." -> "Not a name for a file"
        trimmed in taken -> "That name is taken"
        else -> null
    }
    val valid = trimmed.isNotEmpty() && problem == null && trimmed != initial
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                field,
                { field = it },
                Modifier.focusRequester(focus),
                singleLine = true,
                label = { Text("Name") },
                isError = problem != null,
                supportingText = problem?.let { { Text(it) } },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { if (valid) onDone(trimmed) }),
            )
        },
        confirmButton = { TextButton({ onDone(trimmed) }, enabled = valid) { Text(if (initial.isEmpty()) "Create" else "Rename") } },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ConflictDialog(taken: Set<String>, onDismiss: () -> Unit, onChoose: (Conflict) -> Unit) {
    val single = taken.singleOrNull()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (single != null) "$single is already there" else "${taken.size} names are already there") },
        text = {
            Text(
                "Replace overwrites what is there; a folder is merged, and files in it are replaced. " +
                    "Keep both uploads under a new name. Skip leaves out what is already there.",
            )
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.End) {
                TextButton({ onChoose(Conflict.SKIP) }) { Text("Skip") }
                TextButton({ onChoose(Conflict.KEEP_BOTH) }) { Text("Keep both") }
                TextButton({ onChoose(Conflict.REPLACE) }) { Text("Replace") }
            }
        },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
    )
}

/** For files that another app shared: choose a folder, then upload them there. */
@Composable
private fun SharedBar(count: Int, enabled: Boolean, onUpload: () -> Unit, onCancel: () -> Unit) {
    Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.primaryContainer) {
        Row(Modifier.navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (count == 1) "Open the folder for the file" else "Open the folder for $count files", Modifier.weight(1f))
            TextButton(onCancel) { Text("Cancel") }
            androidx.compose.material3.Button(onUpload, enabled = enabled) { Text("Upload here") }
        }
    }
}

/** While the folders of a download are listed, before its files are queued. */
@Composable
private fun ListingStrip(listing: FileBrowser.Listing) {
    Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.navigationBarsPadding().padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        listing.name?.let { "Listing $it…" } ?: "Listing ${listing.folders} folders…",
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    val files = listing.files
                    Text(
                        if (files == 1) "1 file found so far" else "$files files found so far",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton({ listing.cancelled.set(true) }) { Text("Cancel") }
            }
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))
        }
    }
}

private fun progressOf(items: List<TransferItem>): Float? {
    val total = items.sumOf { it.total ?: 0L }
    if (total <= 0) return null
    return (items.sumOf { minOf(it.done, it.total ?: it.done) }.toFloat() / total).coerceIn(0f, 1f)
}

@Composable
private fun TransfersStrip(items: List<TransferItem>, onOpen: () -> Unit) {
    val active = items.filter { it.isActive }
    val failed = items.count { it.state is TransferState.Failed }
    val text = when {
        active.isNotEmpty() -> {
            val down = active.count { it.direction == Direction.DOWNLOAD }
            val up = active.size - down
            listOfNotNull(
                "Downloading $down".takeIf { down > 0 },
                "Uploading $up".takeIf { up > 0 },
            ).joinToString(" · ")
        }
        failed > 0 -> if (failed == 1) "1 transfer failed" else "$failed transfers failed"
        else -> {
            val done = items.count { it.state == TransferState.Done }
            val cancelled = items.size - done
            listOfNotNull(
                (if (done == 1) "1 transfer done" else "$done transfers done").takeIf { done > 0 },
                "$cancelled cancelled".takeIf { cancelled > 0 },
            ).joinToString(" · ")
        }
    }
    Surface(
        Modifier.fillMaxWidth().combinedClickable(onClickLabel = "Show transfers", onClick = onOpen),
        color = if (active.isEmpty() && failed > 0) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(Modifier.navigationBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp)) {
            Text(text, style = MaterialTheme.typography.bodyMedium)
            if (active.isNotEmpty()) {
                val progress = progressOf(active)
                if (progress == null) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp)) else LinearProgressIndicator({ progress }, Modifier.fillMaxWidth().padding(top = 6.dp))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TransfersSheet(queue: TransferQueue, items: List<TransferItem>, onDismiss: () -> Unit) {
    val context = LocalContext.current
    ModalBottomSheet(onDismiss) {
        Column(Modifier.navigationBarsPadding()) {
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Transfers", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (items.any { !it.isActive }) TextButton({ queue.clearFinished() }) { Text("Clear finished") }
            }
            LazyColumn {
                items(items, { it.id }) { item ->
                    val state = item.state
                    val status = when (state) {
                        TransferState.Queued -> "Waiting"
                        TransferState.Running -> item.total?.let { "${sizeText(context, item.done)} of ${sizeText(context, it)}" } ?: sizeText(context, item.done)
                        TransferState.Done -> if (item.direction == Direction.DOWNLOAD) "Downloaded" else "Uploaded"
                        TransferState.Cancelled -> "Cancelled"
                        is TransferState.Failed -> state.message
                    }
                    ListItem(
                        headlineContent = { Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        supportingContent = {
                            Column {
                                Text(status, color = if (state is TransferState.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                                if (state == TransferState.Running) {
                                    val total = item.total
                                    if (total != null && total > 0) {
                                        LinearProgressIndicator({ (item.done.toFloat() / total).coerceIn(0f, 1f) }, Modifier.fillMaxWidth().padding(top = 4.dp))
                                    } else {
                                        LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))
                                    }
                                }
                            }
                        },
                        leadingContent = { AppIcon(if (item.direction == Direction.DOWNLOAD) R.drawable.ic_download else R.drawable.ic_upload, null) },
                        trailingContent = {
                            when {
                                item.isActive -> TextButton({ queue.cancel(item) }) { Text("Cancel") }
                                item.canRetry -> TextButton({ queue.retry(item) }) { Text("Retry") }
                            }
                        },
                    )
                }
            }
            Spacer(Modifier.size(16.dp))
        }
    }
}
