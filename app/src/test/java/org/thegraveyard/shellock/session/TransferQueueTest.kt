package org.thegraveyard.shellock.session

import android.os.Looper
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The test is the main thread: what is posted to it runs only inside [settle]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class TransferQueueTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val files = FakeFiles()
    private val opened = mutableListOf<TransferItem>()
    private var now = 0L
    private val queue = TransferQueue(scope, onChange = {}, onOpen = { opened += it }, newTransfer = ::FakeTransfer, clock = { now })
    private val owner = Any()

    private fun settle(what: String = "", condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            check(System.nanoTime() < deadline) { "timed out $what" }
            Thread.sleep(2)
        }
    }

    private fun add(path: String, direction: Direction = Direction.DOWNLOAD, opens: Boolean = false, local: LocalFile = FakeLocalFile()) =
        TransferItem(queue.newId(), owner, direction, path.substringAfterLast('/'), path, 10, local, opens = opens, files = { files })
            .also(queue::add)

    @After
    fun stop() {
        files.held.values.forEach { it.countDown() }
        scope.cancel()
    }

    @Test
    fun `transfers two files at a time`() {
        val holds = (1..3).map { files.hold("/f$it") }
        val items = (1..3).map { add("/f$it") }
        settle("two running") { items.count { it.state == TransferState.Running } == 2 }
        assertEquals(TransferState.Queued, items[2].state)
        holds.forEach { it.countDown() }
        settle("all done") { items.all { it.state == TransferState.Done } }
        assertEquals(2, files.mostAtOnce.get())
        assertEquals(10L, items[0].done)
        assertEquals(emptyList<TransferItem>(), queue.active)
    }

    @Test
    fun `a download is finished, and opened if it was for that`() {
        val local = FakeLocalFile()
        val item = add("/photo.jpg", opens = true, local = local)
        settle("done") { item.state == TransferState.Done }
        assertTrue(local.finished.get())
        assertEquals(listOf(item), opened)
    }

    @Test
    fun `cancelling stops a running transfer and drops a queued one`() {
        files.hold("/a")
        files.hold("/b")
        files.hold("/c")
        val (a, b, c) = listOf(add("/a"), add("/b"), add("/c"))
        val localA = a.local as FakeLocalFile
        settle("running") { a.state == TransferState.Running && b.state == TransferState.Running }
        queue.cancel(c)
        assertEquals(TransferState.Cancelled, c.state)
        queue.cancel(a)
        settle("cancelled") { a.state == TransferState.Cancelled }
        // What was written of it is gone.
        assertTrue(localA.discarded.get())
        files.held.getValue("/b").countDown()
        settle("done") { b.state == TransferState.Done }
        assertEquals(0, (c.local as FakeLocalFile).opened.get())
        assertFalse("/c" in files.transferred)
    }

    @Test
    fun `a failed transfer says why and can be tried again`() {
        files.failing += "/up"
        val local = FakeLocalFile()
        val item = add("/up", Direction.UPLOAD, local = local)
        settle("failed") { item.state is TransferState.Failed }
        assertEquals("Connection lost", (item.state as TransferState.Failed).message)
        // Only downloads leave something on the device to remove.
        assertFalse(local.discarded.get())
        queue.retry(item)
        settle("done") { item.state == TransferState.Done }
        queue.clearFinished()
        assertEquals(emptyList<TransferItem>(), queue.items.toList())
    }

    @Test
    fun `without a connection a transfer fails`() {
        val item = TransferItem(queue.newId(), owner, Direction.DOWNLOAD, "a", "/a", 1, FakeLocalFile(), files = { null })
        queue.add(item)
        settle("failed") { item.state is TransferState.Failed }
    }

    @Test
    fun `measures the speed, and the progress of everything since the queue was idle`() {
        val holds = listOf(files.hold("/a"), files.hold("/b"))
        val a = add("/a")
        val b = add("/b")
        settle("running") { a.state == TransferState.Running && b.state == TransferState.Running }
        // Each has moved half of its 10 bytes: the first progress counts from there.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertEquals(null, queue.speed())

        now = 2000
        holds[0].countDown()
        settle("one done") { a.state == TransferState.Done }
        assertEquals(5L, queue.speed())
        assertEquals(listOf(a, b), queue.batch)
        assertEquals(15L, queue.batch.sumOf { it.done })

        holds[1].countDown()
        settle("both done") { queue.active.isEmpty() }
        assertEquals(null, queue.speed())

        // Once idle, the next transfer starts a new batch.
        val c = add("/c")
        assertEquals(listOf(c), queue.batch)
        settle("c done") { c.state == TransferState.Done }
    }

    @Test
    fun `stopping all says why, and can be tried again`() {
        files.hold("/a")
        files.hold("/b")
        val running = add("/a")
        add("/b")
        val queued = add("/c")
        settle("running") { running.state == TransferState.Running }
        queue.stopAll("out of time")
        settle("stopped") { queue.active.isEmpty() }
        assertTrue(queue.items.all { it.state == TransferState.Failed("out of time") })
        files.held.values.forEach { it.countDown() }
        queue.retry(queued)
        settle("retried") { queued.state == TransferState.Done }
    }

    @Test
    fun `a shared file that never starts is closed again, and is not retried`() {
        files.hold("/a")
        files.hold("/b")
        add("/a", Direction.UPLOAD)
        add("/b", Direction.UPLOAD)
        val cancelled = FakeLocalFile(once = true)
        val stopped = FakeLocalFile(once = true)
        val first = add("/c", Direction.UPLOAD, local = cancelled)
        val second = add("/d", Direction.UPLOAD, local = stopped)
        settle("waiting") { queue.items.count { it.state == TransferState.Running } == 2 }
        queue.cancel(first)
        assertTrue(cancelled.released.get())
        assertFalse(first.canRetry)
        queue.stopAll("out of time")
        assertTrue(stopped.released.get())
        assertFalse(second.canRetry)
        assertEquals(0, cancelled.opened.get() + stopped.opened.get())
    }
}
