package com.wavevpn.app.vpn

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class NativeBlockingGuardTest {

    private fun awaitUninterruptibly(latch: CountDownLatch, timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0L) break
            try {
                if (latch.await(remaining, TimeUnit.MILLISECONDS)) return
            } catch (_: InterruptedException) {
                // Native JNI calls ignore Java Thread.interrupt()
            }
        }
    }

    @Test
    fun runCancellable_returnsTimedOutImmediately_andCleansUpLateResult() = runBlocking {
        val gate = CountDownLatch(1)
        val lateCleanupLatch = CountDownLatch(1)
        val cleanedHandle = AtomicInteger(-1)

        val startMs = System.currentTimeMillis()
        val result = NativeBlockingGuard.runCancellable(
            timeoutMs = 150L,
            onAbandonedSuccess = { handle ->
                cleanedHandle.set(handle)
                lateCleanupLatch.countDown()
            }
        ) {
            // Simulate an uninterruptible blocking JNI call that unblocks AFTER the timeout
            awaitUninterruptibly(gate, 3_000L)
            42
        }
        val elapsedMs = System.currentTimeMillis() - startMs

        assertEquals(BlockingCallResult.TimedOut, result)
        assertTrue("Expected timeout near 150ms, was ${elapsedMs}ms", elapsedMs < 1_000L)

        // Release blocked native call and verify automatic late-handle cleanup runs
        gate.countDown()
        assertTrue("Expected late cleanup callback to fire", lateCleanupLatch.await(2, TimeUnit.SECONDS))
        assertEquals(42, cleanedHandle.get())
    }

    @Test
    fun runCancellable_cancelsImmediatelyWithoutWaitingForBlockedNativeCall() = runBlocking {
        val releaseBlockedCall = CountDownLatch(1)
        val abandonedLatch = CountDownLatch(1)
        val cleanedHandle = AtomicInteger(-1)
        var sawCancellation = false

        val job = launch {
            try {
                NativeBlockingGuard.runCancellable(
                    timeoutMs = 5_000L,
                    onAbandonedSuccess = { handle ->
                        cleanedHandle.set(handle)
                        abandonedLatch.countDown()
                    }
                ) {
                    awaitUninterruptibly(releaseBlockedCall, 5_000L)
                    99
                }
            } catch (ce: CancellationException) {
                sawCancellation = true
                throw ce
            }
        }

        delay(80L)
        val cancelStartMs = System.currentTimeMillis()
        job.cancel()
        job.join()
        val cancelDurationMs = System.currentTimeMillis() - cancelStartMs

        assertTrue("Coroutine should observe CancellationException", sawCancellation)
        assertTrue("Cancel should return immediately, took ${cancelDurationMs}ms", cancelDurationMs < 500L)

        // Unblock the native thread after cancellation and confirm late handle is auto-closed
        releaseBlockedCall.countDown()
        assertTrue("Late result after cancel must invoke cleanup", abandonedLatch.await(2, TimeUnit.SECONDS))
        assertEquals(99, cleanedHandle.get())
    }

    @Test
    fun runSyncWithTimeout_andRunTeardownWithTimeout_boundHungCalls() {
        val blocker = CountDownLatch(1)
        try {
            val syncResult = NativeBlockingGuard.runSyncWithTimeout(120L) {
                blocker.await(3, TimeUnit.SECONDS)
                "ok"
            }
            assertNull(syncResult)

            val teardownCompleted = NativeBlockingGuard.runTeardownWithTimeout(120L) {
                blocker.await(3, TimeUnit.SECONDS)
            }
            assertFalse(teardownCompleted)

            val fastTeardown = NativeBlockingGuard.runTeardownWithTimeout(500L) {
                // Completes immediately
            }
            assertTrue(fastTeardown)
        } finally {
            blocker.countDown()
        }
    }

    @Test
    fun sanitizeDnsServer_validatesIpv4AndIpv6AndRejectsMalformedValues() {
        assertEquals("1.1.1.1", XrayConfigGenerator.sanitizeDnsServer(" 1.1.1.1 ", "8.8.8.8"))
        assertEquals("9.9.9.9", XrayConfigGenerator.sanitizeDnsServer("9.9.9.9", "1.1.1.1"))
        assertEquals("2606:4700:4700::1111", XrayConfigGenerator.sanitizeDnsServer("[2606:4700:4700::1111]", "1.1.1.1"))

        assertEquals("1.1.1.1", XrayConfigGenerator.sanitizeDnsServer("", "1.1.1.1"))
        assertEquals("1.1.1.1", XrayConfigGenerator.sanitizeDnsServer("dns.google", "1.1.1.1"))
        assertEquals("1.1.1.1", XrayConfigGenerator.sanitizeDnsServer("https://1.1.1.1/dns-query", "1.1.1.1"))
        assertEquals("1.1.1.1", XrayConfigGenerator.sanitizeDnsServer("1.1.1.1:53", "1.1.1.1"))
        assertEquals("8.8.8.8", XrayConfigGenerator.sanitizeDnsServer("999.1.1.1", "8.8.8.8"))
    }
}
