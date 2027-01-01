package org.thegraveyard.shellock.session

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.thegraveyard.shellock.core.EntryKind
import org.thegraveyard.shellock.core.FilesException
import org.thegraveyard.shellock.core.NoHandle
import org.thegraveyard.shellock.core.RemoteEntry
import org.thegraveyard.shellock.core.RemoteFiles
import org.thegraveyard.shellock.core.Transfer

class FakeTransfer : Transfer(NoHandle) {
    val bytes = AtomicLong()
    val cancelled = CountDownLatch(1)

    override fun done() = bytes.get().toULong()

    override fun cancel() = cancelled.countDown()

    override fun close() {}
}

fun file(path: String, size: Long = 10) =
    RemoteEntry(path.substringAfterLast('/'), path, EntryKind.FILE, false, size.toULong(), null, null)

fun folder(path: String, link: Boolean = false) =
    RemoteEntry(path.substringAfterLast('/'), path, EntryKind.FOLDER, link, 0u, null, null)

/**
 * Remote files in memory. A transfer or listing of a path in [held] waits until it is released, and
 * a transfer in [failing] fails once.
 */
open class FakeFiles(private val tree: Map<String, List<RemoteEntry>> = emptyMap()) : RemoteFiles(NoHandle) {
    val held = ConcurrentHashMap<String, CountDownLatch>()
    val failing = ConcurrentHashMap.newKeySet<String>()
    val transferred = ConcurrentHashMap.newKeySet<String>()
    val created = ConcurrentHashMap.newKeySet<String>()
    val running = AtomicInteger()
    val mostAtOnce = AtomicInteger()
    val ended = AtomicBoolean()

    /** Folders that are gone by now. */
    val gone = ConcurrentHashMap.newKeySet<String>()

    fun hold(path: String) = CountDownLatch(1).also { held[path] = it }

    override fun home() = "/home/me"

    /** How often a folder was listed. */
    val listings = AtomicInteger()

    override fun list(path: String): List<RemoteEntry> {
        listings.incrementAndGet()
        held[path]?.await(10, TimeUnit.SECONDS)
        if (path in gone) throw FilesException.NotFound("$path: no such file")
        return tree[path] ?: throw FilesException.NotFound("$path: no such file")
    }

    override fun createDir(path: String) {
        if (!created.add(path)) throw FilesException.Exists("$path already exists")
    }

    private fun transfer(path: String, transfer: Transfer): ULong {
        val now = running.incrementAndGet()
        mostAtOnce.accumulateAndGet(now, ::maxOf)
        try {
            (transfer as FakeTransfer).bytes.set(5)
            val hold = held[path]
            if (hold != null) {
                while (!hold.await(5, TimeUnit.MILLISECONDS)) {
                    if (transfer.cancelled.count == 0L) throw FilesException.Cancelled()
                }
            }
            if (failing.remove(path)) throw FilesException.ConnectionLost("connection lost")
            transfer.bytes.set(10)
            transferred += path
            return 10u
        } finally {
            running.decrementAndGet()
        }
    }

    override fun download(path: String, fd: Int, transfer: Transfer) = transfer(path, transfer)

    override fun upload(fd: Int, path: String, modified: Long?, transfer: Transfer) = transfer(path, transfer)

    override fun end() = ended.set(true)

    override fun close() {}
}

/** A file on the device that only counts what happens to it. */
class FakeLocalFile(override val once: Boolean = false) : LocalFile {
    val opened = AtomicInteger()
    val finished = AtomicBoolean()
    val discarded = AtomicBoolean()

    override fun open(): Int {
        opened.incrementAndGet()
        return -1
    }

    override fun finish() = finished.set(true)

    override fun discard() = discarded.set(true)

    val released = AtomicBoolean()

    override fun release() = released.set(true)
}

/** A login for files only, which has logged in once told to. */
class FakeFilesSession(val remote: FakeFiles) : org.thegraveyard.shellock.core.Session(NoHandle) {
    private val events = java.util.concurrent.LinkedBlockingQueue<org.thegraveyard.shellock.core.SessionEvent>()
    private var ended = false

    fun emit(event: org.thegraveyard.shellock.core.SessionEvent) = events.put(event)

    override fun nextEvent(): org.thegraveyard.shellock.core.SessionEvent? {
        if (ended) return null
        return events.take().also { if (it is org.thegraveyard.shellock.core.SessionEvent.Closed) ended = true }
    }

    override fun files(): RemoteFiles = remote

    override fun disconnect() = emit(org.thegraveyard.shellock.core.SessionEvent.Closed(org.thegraveyard.shellock.core.CloseReason.LOCAL_CLOSE, ""))

    override fun answerHostKey(accept: Boolean) {}

    override fun close() {}
}
