package com.hakimi.remote

import com.jcraft.jsch.Session
import com.jcraft.jsch.SocketFactory
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Generation-scoped cancellation & active I/O tracker shared by [T3TunnelService] and
 * [SshTunnelService].
 *
 * Each tracked [Socket] and [Session] is tagged with its owning generation so asynchronous
 * teardown (`abortIoBefore(minKeepGen)`) can close in-flight sockets from superseded/stopped
 * generations on a dedicated teardown executor without ever blocking on the single-threaded
 * connect executor AND without ever clobbering a newer generation started immediately after.
 */
internal class TunnelIoTracker {

    private val generation = AtomicLong(0L)
    private val activeSockets = ConcurrentHashMap<Socket, Long>()
    private val activeSessions = ConcurrentHashMap<Session, Long>()

    fun currentGeneration(): Long = generation.get()

    fun beginGeneration(): Long = generation.incrementAndGet()

    fun invalidate(): Long = generation.incrementAndGet()

    fun isCurrent(gen: Long): Boolean = generation.get() == gen

    fun trackSocket(gen: Long, socket: Socket): Boolean {
        activeSockets[socket] = gen
        if (!isCurrent(gen)) {
            if (activeSockets.remove(socket, gen)) {
                closeQuietly(socket)
            }
            return false
        }
        return true
    }

    fun untrackSocket(socket: Socket) {
        activeSockets.remove(socket)
    }

    fun trackSession(gen: Long, session: Session): Boolean {
        activeSessions[session] = gen
        if (!isCurrent(gen)) {
            if (activeSessions.remove(session, gen)) {
                disconnectQuietly(session)
            }
            return false
        }
        return true
    }

    fun untrackSession(session: Session) {
        activeSessions.remove(session)
    }

    /**
     * Closes every tracked socket and disconnects every tracked session belonging to a generation
     * strictly older than [minKeepGen]. Sockets are closed first to unblock in-flight TCP SYN /
     * SSH handshake I/O immediately. Safe to call from any non-UI thread.
     */
    fun abortIoBefore(minKeepGen: Long) {
        val socketsToClose = mutableListOf<Socket>()
        val sockIter = activeSockets.entries.iterator()
        while (sockIter.hasNext()) {
            val entry = sockIter.next()
            if (entry.value < minKeepGen) {
                if (activeSockets.remove(entry.key, entry.value)) {
                    socketsToClose.add(entry.key)
                }
            }
        }
        for (sock in socketsToClose) {
            closeQuietly(sock)
        }

        val sessionsToDisconnect = mutableListOf<Session>()
        val sessIter = activeSessions.entries.iterator()
        while (sessIter.hasNext()) {
            val entry = sessIter.next()
            if (entry.value < minKeepGen) {
                if (activeSessions.remove(entry.key, entry.value)) {
                    sessionsToDisconnect.add(entry.key)
                }
            }
        }
        for (sess in sessionsToDisconnect) {
            disconnectQuietly(sess)
        }
    }

    /**
     * Convenience helper that aborts all currently tracked I/O strictly older than the current
     * generation (typically called right after [invalidate] or [beginGeneration]).
     */
    fun abortStaleIo() {
        abortIoBefore(generation.get())
    }

    fun createConnectSocketFactory(gen: Long, connectTimeoutMs: Int): CancellableConnectSocketFactory {
        return CancellableConnectSocketFactory(this, gen, connectTimeoutMs)
    }

    /**
     * Sleeps up to [durationMs] while remaining responsive to both [invalidate] and
     * [Thread.interrupt]. Returns true if the full delay elapsed while [gen] stayed current.
     */
    fun interruptibleSleep(gen: Long, durationMs: Long, sliceMs: Long = 100L): Boolean {
        if (durationMs <= 0L) return isCurrent(gen)
        val step = sliceMs.coerceAtLeast(10L)
        val deadline = System.nanoTime() + durationMs * 1_000_000L
        while (isCurrent(gen)) {
            val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) return isCurrent(gen)
            try {
                Thread.sleep(remainingMs.coerceAtMost(step))
            } catch (_: InterruptedException) {
                return false
            }
        }
        return false
    }

    class CancellableConnectSocketFactory(
        private val tracker: TunnelIoTracker,
        private val gen: Long,
        private val connectTimeoutMs: Int
    ) : SocketFactory {

        private val createdSockets = CopyOnWriteArrayList<Socket>()

        override fun createSocket(host: String, port: Int): Socket {
            if (!tracker.isCurrent(gen)) {
                throw IOException("SSH connection cancelled")
            }
            val socket = Socket()
            if (!tracker.trackSocket(gen, socket)) {
                throw IOException("SSH connection cancelled")
            }
            createdSockets.add(socket)
            try {
                socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
                if (!tracker.isCurrent(gen)) {
                    tracker.untrackSocket(socket)
                    createdSockets.remove(socket)
                    closeQuietly(socket)
                    throw IOException("SSH connection cancelled")
                }
                return socket
            } catch (e: Throwable) {
                tracker.untrackSocket(socket)
                createdSockets.remove(socket)
                closeQuietly(socket)
                throw e
            }
        }

        override fun getInputStream(socket: Socket): InputStream = socket.getInputStream()

        override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()

        /**
         * Detaches connecting sockets from [TunnelIoTracker] once `Session.connect()` finishes
         * (the live [Session] itself remains tracked for subsequent disconnect).
         */
        fun releaseConnectSockets() {
            for (sock in createdSockets) {
                tracker.untrackSocket(sock)
            }
            createdSockets.clear()
        }
    }

    companion object {
        fun closeQuietly(socket: Socket?) {
            if (socket == null) return
            try {
                socket.close()
            } catch (_: Throwable) {
            }
        }

        fun disconnectQuietly(session: Session?) {
            if (session == null) return
            try {
                session.disconnect()
            } catch (_: Throwable) {
            }
        }
    }
}
