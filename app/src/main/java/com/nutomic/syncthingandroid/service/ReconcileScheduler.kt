package com.nutomic.syncthingandroid.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A single owner of scan / merge / commit for one mapping. Switching policy keeps the
 * observers, dirty scopes and worker alive. In smart sleep there is no periodic job.
 * The next legal check asks for a full pass and waits for its own batch, never an
 * already-running pass which may have scanned before a concurrent observer hint.
 */
internal class ReconcileScheduler(
    private val scope: CoroutineScope,
    private val debounceMs: Long = RECONCILE_DEBOUNCE_MS,
    private val fullIntervalMs: Long = FULL_RECONCILE_INTERVAL_MS,
    private val reconcile: suspend (full: Boolean) -> Unit,
    private val onFailure: (Throwable) -> Unit,
    private val sleepingDebounceMs: Long = SLEEP_HINT_MS,
) {
    companion object {
        const val RECONCILE_DEBOUNCE_MS = 300L
        const val FULL_RECONCILE_INTERVAL_MS = 5 * 60 * 1000L

        // Provider URIs are usually imprecise. Batch them before doing the more
        // expensive local verification. Only committed changes reach the run policy.
        private const val SLEEP_HINT_MS = 5_000L
    }

    private val signal = Channel<Unit>(Channel.CONFLATED)
    private val urgent = Channel<Unit>(Channel.CONFLATED)
    private var worker: Job? = null
    private var fallback: Job? = null
    private var sleeping = false
    private var pending = false
    private var pendingFull = false
    private var waiter: CompletableDeferred<Boolean>? = null
    private var executing = false
    private var executingWaiter: CompletableDeferred<Boolean>? = null

    val busy: Boolean
        @Synchronized get() = worker != null && (executing || pending)

    @Synchronized
    fun start(sleeping: Boolean = false, initialPass: Boolean = !sleeping) {
        if (worker != null) return
        this.sleeping = sleeping
        worker = scope.launch {
            for (ignored in signal) {
                val waitMs = synchronized(this@ReconcileScheduler) {
                    if (this@ReconcileScheduler.sleeping) sleepingDebounceMs else debounceMs
                }
                // A fixed window from the first hint prevents starvation under continuous load.
                withTimeoutOrNull(waitMs) { urgent.receive() }
                val full = synchronized(this@ReconcileScheduler) {
                    if (worker == null) return@launch
                    signal.tryReceive()
                    urgent.tryReceive()
                    executing = true
                    executingWaiter = waiter
                    waiter = null
                    pending = false
                    val full = pendingFull
                    pendingFull = false
                    full
                }
                var success = false
                try {
                    reconcile(full)
                    success = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    onFailure(e)
                } finally {
                    val done = synchronized(this@ReconcileScheduler) {
                        executing = false
                        executingWaiter.also { executingWaiter = null }
                    }
                    done?.complete(success)
                }
            }
        }
        if (initialPass) enqueue(full = true, immediate = true)
        if (!sleeping) startFallback()
    }

    @Synchronized
    fun setSleeping(value: Boolean, catchUp: Boolean = true) {
        if (worker == null || sleeping == value) return
        sleeping = value
        if (value) {
            fallback?.cancel()
            fallback = null
        } else {
            if (catchUp) enqueue(full = true, immediate = true)
            startFallback()
        }
    }

    private fun startFallback() {
        fallback = scope.launch {
            while (isActive) {
                delay(fullIntervalMs)
                synchronized(this@ReconcileScheduler) {
                    if (!sleeping) requestReconcile(full = true)
                }
            }
        }
    }

    @Synchronized
    fun requestReconcile(full: Boolean = false) {
        if (worker != null) enqueue(full, immediate = false)
    }

    private fun enqueue(full: Boolean, immediate: Boolean) {
        pendingFull = pendingFull || full
        if (!pending) {
            pending = true
            signal.trySend(Unit)
        }
        if (immediate) urgent.trySend(Unit)
    }

    /** Multiple callers waiting for the same queued verification share its result. */
    suspend fun awaitFullPass(): Boolean {
        val result = synchronized(this) {
            if (worker == null) return false
            val next = waiter ?: CompletableDeferred<Boolean>().also { waiter = it }
            enqueue(full = true, immediate = true)
            next
        }
        return result.await()
    }

    @Synchronized
    fun stop() {
        worker?.cancel()
        fallback?.cancel()
        worker = null
        fallback = null
        signal.close()
        urgent.close()
        waiter?.complete(false)
        executingWaiter?.complete(false)
        waiter = null
        executingWaiter = null
    }
}
