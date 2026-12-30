package com.wavevpn.app.vpn

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

sealed interface BlockingCallResult<out T> {
    data class Success<T>(val value: T) : BlockingCallResult<T>
    data class Failure(val error: Throwable) : BlockingCallResult<Nothing>
    data object TimedOut : BlockingCallResult<Nothing>
}

/**
 * Executes non-cancellable blocking JNI / DNS / socket calls on bounded daemon thread pools
 * so coroutine cancellation and timeouts ALWAYS trigger immediately without waiting for stuck
 * native or system threads, while preventing unbounded thread growth on blackholed networks.
 * Teardown operations run on a dedicated isolated pool so disconnect is never starved by pings/DNS.
 */
object NativeBlockingGuard {

    private val ioThreadCounter = AtomicInteger(1)
    private val teardownThreadCounter = AtomicInteger(1)

    private fun daemonFactory(prefix: String, counter: AtomicInteger) = ThreadFactory { runnable ->
        Thread(runnable, "$prefix-${counter.getAndIncrement()}").apply {
            isDaemon = true
        }
    }

    /** Bounded pool for DNS lookups, pings, and native startup calls (max 32 threads, zero queueing). */
    private val blockingExecutor = ThreadPoolExecutor(
        4,
        32,
        30L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        daemonFactory("WaveVpn-IO", ioThreadCounter),
        ThreadPoolExecutor.AbortPolicy()
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    /** Dedicated control-plane pool for stopXray / TProxyStopService / awgTurnOff teardowns. */
    private val teardownExecutor = ThreadPoolExecutor(
        2,
        8,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(32),
        daemonFactory("WaveVpn-Stop", teardownThreadCounter),
        ThreadPoolExecutor.DiscardOldestPolicy()
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    /**
     * Synchronous bounded execution for non-suspend callers (such as DNS lookup).
     * Returns `null` if [block] fails, exceeds [timeoutMs], or pool is temporarily saturated.
     */
    fun <T> runSyncWithTimeout(timeoutMs: Long, block: () -> T): T? {
        val future = try {
            blockingExecutor.submit<T> { block() }
        } catch (_: RejectedExecutionException) {
            return null
        }
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            null
        } catch (_: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            null
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Synchronous bounded teardown helper (e.g., `TProxyStopService`, `LibXray.stopXray`, `awgTurnOff`).
     * Returns `true` if [block] completed (or threw) within [timeoutMs], `false` if it hung past [timeoutMs].
     */
    fun runTeardownWithTimeout(timeoutMs: Long, block: () -> Unit): Boolean {
        val future = try {
            teardownExecutor.submit {
                runCatching { block() }
            }
        } catch (_: RejectedExecutionException) {
            return false
        }
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
            true
        } catch (_: TimeoutException) {
            future.cancel(true)
            false
        } catch (_: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            false
        } catch (_: Throwable) {
            true
        }
    }

    /**
     * Suspendable, immediately-cancellable wrapper around blocking JNI/DNS/socket calls.
     * - If the calling coroutine is cancelled, throws [CancellationException] immediately without blocking.
     * - If [timeoutMs] elapses (or pool is saturated), returns [BlockingCallResult.TimedOut] immediately.
     * - If [block] eventually returns a value AFTER cancellation or timeout, [onAbandonedSuccess]
     *   is invoked automatically on the worker thread so late-arriving native handles/tunnels are torn down.
     */
    suspend fun <T> runCancellable(
        timeoutMs: Long,
        onAbandonedSuccess: ((T) -> Unit)? = null,
        block: () -> T
    ): BlockingCallResult<T> {
        val deferred = CompletableDeferred<BlockingCallResult<T>>()
        val abandoned = AtomicBoolean(false)

        val future = try {
            blockingExecutor.submit {
                try {
                    val value = block()
                    if (abandoned.get() || !deferred.complete(BlockingCallResult.Success(value))) {
                        runCatching { onAbandonedSuccess?.invoke(value) }
                    }
                } catch (err: Throwable) {
                    deferred.complete(BlockingCallResult.Failure(err))
                }
            }
        } catch (_: RejectedExecutionException) {
            return BlockingCallResult.TimedOut
        }

        return try {
            val result = withTimeoutOrNull(timeoutMs) {
                deferred.await()
            }
            if (result == null) {
                abandoned.set(true)
                future.cancel(true)
                // Handle the narrow race where block() completed right as timeout fired
                if (deferred.isCompleted) {
                    val completed = runCatching { deferred.getCompleted() }.getOrNull()
                    if (completed is BlockingCallResult.Success) {
                        runCatching { onAbandonedSuccess?.invoke(completed.value) }
                    }
                }
                BlockingCallResult.TimedOut
            } else {
                result
            }
        } catch (ce: CancellationException) {
            abandoned.set(true)
            future.cancel(true)
            if (deferred.isCompleted) {
                val completed = runCatching { deferred.getCompleted() }.getOrNull()
                if (completed is BlockingCallResult.Success) {
                    runCatching { onAbandonedSuccess?.invoke(completed.value) }
                }
            }
            throw ce
        }
    }
}
