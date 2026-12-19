package com.hakimi.remote

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class TunnelCancellationTest {

    @Test
    fun ioTracker_abortsBlockedSocketIoImmediatelyOnInvalidate() {
        val tracker = TunnelIoTracker()
        val gen = tracker.beginGeneration()
        val sf = tracker.createConnectSocketFactory(gen, 12_000)

        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            val acceptThread = Thread {
                try {
                    val accepted = server.accept()
                    // Keep peer open without writing so client blocks in read() until aborted.
                    Thread.sleep(3_000L)
                    accepted.close()
                } catch (_: Throwable) {
                }
            }
            acceptThread.isDaemon = true
            acceptThread.start()

            val blockingStarted = CountDownLatch(1)
            val aborted = CountDownLatch(1)
            val unblockElapsedMs = AtomicLong(-1L)
            val worker = Thread {
                try {
                    val sock = sf.createSocket("127.0.0.1", server.localPort)
                    sock.soTimeout = 12_000
                    blockingStarted.countDown()
                    val t0 = System.nanoTime()
                    try {
                        sock.getInputStream().read()
                    } catch (_: IOException) {
                        unblockElapsedMs.set((System.nanoTime() - t0) / 1_000_000L)
                        aborted.countDown()
                    }
                } catch (_: Throwable) {
                } finally {
                    sf.releaseConnectSockets()
                }
            }
            worker.start()

            assertTrue("Worker should enter blocking socket read", blockingStarted.await(2, TimeUnit.SECONDS))
            Thread.sleep(40L)
            val stopStartNs = System.nanoTime()
            val stopGen = tracker.invalidate()
            tracker.abortIoBefore(stopGen)

            assertTrue("Blocked socket read must unblock promptly on abort", aborted.await(1, TimeUnit.SECONDS))
            val cancelLatencyMs = (System.nanoTime() - stopStartNs) / 1_000_000L
            assertTrue("Cancel latency should be < 500ms, was ${cancelLatencyMs}ms", cancelLatencyMs < 500L)
            worker.join(1_000L)
        }
    }

    @Test
    fun ioTracker_abortIoBeforePreservesNewerGenerationSockets() {
        val tracker = TunnelIoTracker()
        val gen1 = tracker.beginGeneration()
        val sock1 = Socket()
        assertTrue(tracker.trackSocket(gen1, sock1))

        val gen2 = tracker.beginGeneration()
        val sock2 = Socket()
        assertTrue(tracker.trackSocket(gen2, sock2))

        // Asynchronous teardown of gen1 must close sock1 but leave gen2's sock2 untouched.
        tracker.abortIoBefore(gen2)
        assertTrue(sock1.isClosed)
        assertFalse(sock2.isClosed)

        val endGen = tracker.invalidate()
        tracker.abortIoBefore(endGen)
        assertTrue(sock2.isClosed)
    }

    @Test
    fun ioTracker_trackSocketRejectsAndClosesStaleGeneration() {
        val tracker = TunnelIoTracker()
        val gen1 = tracker.beginGeneration()
        tracker.invalidate()

        val staleSock = Socket()
        assertFalse(tracker.trackSocket(gen1, staleSock))
        assertTrue(staleSock.isClosed)
    }

    @Test
    fun ioTracker_connectSocketFactoryRejectsCancelledGenerationImmediately() {
        val tracker = TunnelIoTracker()
        val gen = tracker.beginGeneration()
        val sf = tracker.createConnectSocketFactory(gen, 12_000)
        tracker.invalidate()

        try {
            sf.createSocket("127.0.0.1", 1)
            fail("Expected IOException for cancelled generation")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("cancelled", ignoreCase = true))
        }
    }

    @Test
    fun ioTracker_interruptibleSleepExitsPromptlyOnInvalidate() {
        val tracker = TunnelIoTracker()
        val gen = tracker.beginGeneration()
        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val result = AtomicBoolean(true)

        val worker = Thread {
            started.countDown()
            result.set(tracker.interruptibleSleep(gen, 12_000L, sliceMs = 50L))
            finished.countDown()
        }
        worker.start()

        assertTrue(started.await(1, TimeUnit.SECONDS))
        Thread.sleep(30L)
        val t0 = System.nanoTime()
        tracker.invalidate()

        assertTrue("interruptibleSleep should exit promptly after invalidate", finished.await(1, TimeUnit.SECONDS))
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertFalse("interruptibleSleep must return false when invalidated", result.get())
        assertTrue("Expected exit < 500ms, got ${elapsedMs}ms", elapsedMs < 500L)
        worker.join(1_000L)
    }

    @Test
    fun sshTunnelService_commandSeqAndDestroySnapshotPolicies() {
        assertTrue(SshTunnelService.shouldAcceptCommandSeq(intentSeq = 0L, latestSeq = 3L))
        assertTrue(SshTunnelService.shouldAcceptCommandSeq(intentSeq = 3L, latestSeq = 3L))
        assertFalse(SshTunnelService.shouldAcceptCommandSeq(intentSeq = 2L, latestSeq = 3L))

        assertTrue(SshTunnelService.shouldResetSnapshotOnDestroy(TunnelPhase.CONNECTED))
        assertTrue(SshTunnelService.shouldResetSnapshotOnDestroy(TunnelPhase.CONNECTING))
        assertFalse(SshTunnelService.shouldResetSnapshotOnDestroy(TunnelPhase.ERROR))
        assertFalse(SshTunnelService.shouldResetSnapshotOnDestroy(TunnelPhase.DISCONNECTED))
    }
}
