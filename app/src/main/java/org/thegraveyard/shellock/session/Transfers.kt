package org.thegraveyard.shellock.session

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.thegraveyard.shellock.core.FilesException
import org.thegraveyard.shellock.core.RemoteFilesInterface
import org.thegraveyard.shellock.core.Transfer

/** Files transferred at the same time. */
private const val AT_ONCE = 2

/** In milliseconds. */
private const val PROGRESS_INTERVAL = 250L

/** The speed is measured over this many milliseconds. */
private const val SPEED_WINDOW = 5000L

/** Too short to tell a speed. */
private const val SPEED_MIN_SPAN = 1000L

enum class Direction { DOWNLOAD, UPLOAD }

sealed interface TransferState {
    data object Queued : TransferState
    data object Running : TransferState
    data object Done : TransferState
    data object Cancelled : TransferState
    data class Failed(val message: String) : TransferState
}

/** One file on its way. Main thread only. */
class TransferItem(
    val id: Long,
    /** The file browser it belongs to. */
    val owner: Any,
    val direction: Direction,
    val name: String,
    val remotePath: String,
    /** In bytes, if known. */
    val total: Long?,
    val local: LocalFile,
    /** Uploads: seconds since 1970. */
    val modified: Long? = null,
    /** Downloads: to open in another app once complete. */
    val opens: Boolean = false,
    private val files: () -> RemoteFilesInterface?,
) {
    var done by mutableLongStateOf(0)
        internal set
    var state by mutableStateOf<TransferState>(TransferState.Queued)
        internal set

    val isActive get() = state == TransferState.Queued || state == TransferState.Running
    val canRetry get() = (state is TransferState.Failed || state == TransferState.Cancelled) && !local.once

    internal var transfer: Transfer? = null

    /** Why it was stopped, if not by the user. */
    internal var stopped: String? = null
    internal var job: Job? = null

    internal fun remote() = files()
}

/**
 * Downloads and uploads, a few at a time. They go on while the file browser is closed, as long as
 * its connection lasts. Main thread only.
 */
class TransferQueue(
    private val scope: CoroutineScope,
    private val onChange: () -> Unit,
    private val onOpen: (TransferItem) -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val newTransfer: () -> Transfer = { Transfer() },
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    val items = mutableStateListOf<TransferItem>()
    private val slots = Semaphore(AT_ONCE)
    private var nextId = 1L

    val active get() = items.filter { it.isActive }

    fun newId() = nextId++

    /** What started since the queue was last idle, for the progress of them all. */
    private val batchIds = mutableSetOf<Long>()
    val batch get() = items.filter { it.id in batchIds }

    /** Bytes moved by all transfers, and when, to measure the speed. */
    private var moved = 0L
    private val samples = ArrayDeque<Pair<Long, Long>>()

    private fun progress(item: TransferItem, done: Long) {
        moved += (done - item.done).coerceAtLeast(0)
        item.done = done
        val now = clock()
        samples.addLast(now to moved)
        while (now - samples.first().first > SPEED_WINDOW) samples.removeFirst()
    }

    /** Bytes a second over the last few seconds, or null before that can be told. */
    fun speed(): Long? {
        if (active.isEmpty()) return null
        val now = clock()
        while (samples.isNotEmpty() && now - samples.first().first > SPEED_WINDOW) samples.removeFirst()
        val (then, before) = samples.firstOrNull() ?: return null
        val span = now - then
        return if (span < SPEED_MIN_SPAN) null else (moved - before) * 1000 / span
    }

    fun add(item: TransferItem) {
        items += item
        start(item)
    }

    private fun start(item: TransferItem) {
        item.stopped = null
        // A new item counts as queued already.
        if (active.none { it !== item }) {
            batchIds.clear()
            samples.clear()
        }
        batchIds += item.id
        item.state = TransferState.Queued
        item.done = 0
        item.job = scope.launch {
            slots.withPermit { run(item) }
            onChange()
        }
        onChange()
    }

    private suspend fun run(item: TransferItem) {
        if (item.state != TransferState.Queued) return
        val files = item.remote() ?: return item.fail("Not connected")
        val transfer = newTransfer()
        item.transfer = transfer
        item.state = TransferState.Running
        onChange()
        val progress = scope.launch {
            while (true) {
                delay(PROGRESS_INTERVAL)
                progress(item, transfer.done().toLong())
            }
        }
        try {
            withContext(io) {
                val fd = item.local.open()
                when (item.direction) {
                    Direction.DOWNLOAD -> files.download(item.remotePath, fd, transfer)
                    Direction.UPLOAD -> files.upload(fd, item.remotePath, item.modified, transfer)
                }
                if (item.direction == Direction.DOWNLOAD) item.local.finish()
            }
            progress(item, transfer.done().toLong())
            item.state = TransferState.Done
            if (item.opens) onOpen(item)
        } catch (e: FilesException) {
            discard(item)
            val stopped = item.stopped
            when {
                e !is FilesException.Cancelled -> item.fail(e.text)
                stopped != null -> item.fail(stopped)
                else -> {
                    item.state = TransferState.Cancelled
                    ended(item)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Such as a file that could not be opened: nothing may leave the transfer running forever.
            discard(item)
            item.fail("On this device: ${e.message}")
        } finally {
            progress.cancel()
            item.transfer = null
            transfer.close()
        }
    }

    private suspend fun discard(item: TransferItem) {
        if (item.direction == Direction.DOWNLOAD) withContext(io) { runCatching { item.local.discard() } }
    }

    private fun TransferItem.fail(message: String) {
        state = TransferState.Failed(message)
        ended(this)
    }

    /** Closes a shared file that its transfer will not read after all; it cannot be retried. */
    private fun ended(item: TransferItem) {
        runCatching { item.local.release() }
    }

    fun cancel(item: TransferItem) {
        when (item.state) {
            TransferState.Queued -> {
                item.job?.cancel()
                item.state = TransferState.Cancelled
                ended(item)
                onChange()
            }
            TransferState.Running -> item.transfer?.cancel()
            else -> {}
        }
    }

    fun cancelAll() = items.toList().forEach(::cancel)

    /** Ends every transfer as failed, for [reason], so that it can be tried again. */
    fun stopAll(reason: String) {
        for (item in items.toList()) {
            when (item.state) {
                TransferState.Queued -> {
                    item.job?.cancel()
                    item.fail(reason)
                }
                TransferState.Running -> {
                    item.stopped = reason
                    item.transfer?.cancel()
                }
                else -> {}
            }
        }
        onChange()
    }

    fun retry(item: TransferItem) {
        if (item.canRetry) start(item)
    }

    fun clearFinished() {
        items.removeAll { !it.isActive }
        onChange()
    }

    /** Those of [owner], which is ending. */
    fun forget(owner: Any) {
        items.filter { it.owner === owner }.forEach(::cancel)
        items.removeAll { it.owner === owner && !it.isActive }
    }
}
