package org.thegraveyard.shellock

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.thegraveyard.shellock.session.LocalFiles
import org.thegraveyard.shellock.session.UploadSource
import org.thegraveyard.shellock.ui.ShellockTheme

/**
 * Where other apps share files to upload. It opens them at once, while it may still read them,
 * and leaves choosing where they go to [MainActivity]. Opening may mean fetching them, such as
 * from a cloud app, so it happens in the background while this shows how far it got.
 */
class ShareActivity : ComponentActivity() {
    private val opening = SharedFiles()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uris = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> emptyList()
        }
        // Only what others offer: never this app's own files.
        val outside = uris.filter { it.scheme == "content" && it.authority?.startsWith(packageName) != true }
        if (outside.isEmpty()) return showApp()
        setContent { ShellockTheme { Opening(outside.size, onCancel = ::finish) } }
        lifecycleScope.launch {
            LocalFiles(this@ShareActivity).shared(outside, opening::add)
            val opened = opening.take()
            container.shared.value?.forEach { it.file.release() }
            container.shared.value = opened.ifEmpty { null }
            showApp()
        }
    }

    override fun onDestroy() {
        // Left, or turned, before they were handed over: closed again. A new one opens them anew.
        opening.close()
        super.onDestroy()
    }

    private fun showApp() {
        startActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setClass(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        finish()
    }
}

/** Shared files being opened: handed over once, or closed if that never happens. */
internal class SharedFiles {
    private val files = mutableListOf<UploadSource>()
    private var closed = false

    @Synchronized
    fun add(source: UploadSource) {
        if (closed) source.file.release() else files += source
    }

    /** What was opened; later ones are closed. */
    @Synchronized
    fun take(): List<UploadSource> {
        closed = true
        return files.toList().also { files.clear() }
    }

    @Synchronized
    fun close() {
        closed = true
        files.forEach { it.file.release() }
        files.clear()
    }
}

@Composable
private fun Opening(count: Int, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        confirmButton = {},
        dismissButton = { TextButton(onCancel) { Text("Cancel") } },
        title = { Text(if (count == 1) "Opening the file…" else "Opening $count files…") },
        text = { LinearProgressIndicator(Modifier.fillMaxWidth()) },
    )
}
