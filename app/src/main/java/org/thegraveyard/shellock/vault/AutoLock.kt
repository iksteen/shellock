package org.thegraveyard.shellock.vault

import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Locks the vault when the app has been in the background for a while. */
class AutoLock(
    private val scope: CoroutineScope,
    private val timeout: () -> Duration,
    private val clock: TimeSource,
    private val lock: suspend () -> Unit,
) {
    private var left: TimeMark? = null
    private var timer: Job? = null

    fun onBackground() {
        left = clock.markNow()
        timer?.cancel()
        timer = scope.launch {
            delay(timeout())
            lock()
        }
    }

    /** Android may have frozen the timer, so the elapsed time decides. */
    suspend fun onForeground() {
        timer?.cancel()
        timer = null
        val expired = left?.let { it.elapsedNow() >= timeout() } == true
        left = null
        if (expired) lock()
    }
}
