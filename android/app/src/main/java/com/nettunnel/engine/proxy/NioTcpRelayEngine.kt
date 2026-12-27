package com.nettunnel.engine.proxy

import android.util.Log
import com.nettunnel.engine.stats.TunnelStats
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single-thread Java NIO Selector relay engine using direct off-heap ByteBuffers.
 * Replaces 2-blocking-threads-per-TCP-connection with one lightweight event loop,
 * dramatically cutting thread overhead and phone heat during sustained multi-GB downloads.
 */
object NioTcpRelayEngine {

    private const val TAG = "NioTcpRelayEngine"
    private const val DIRECT_BUF_SIZE = 64 * 1024
    private const val IDLE_TIMEOUT_MS = 90_000L
    private const val HALF_CLOSE_TIMEOUT_MS = 15_000L
    private const val SWEEP_INTERVAL_MS = 10_000L

    private class RelayPair(
        val client: SocketChannel,
        val remote: SocketChannel,
        val epoch: Long
    ) {
        val c2r: ByteBuffer = ByteBuffer.allocateDirect(DIRECT_BUF_SIZE)
        val r2c: ByteBuffer = ByteBuffer.allocateDirect(DIRECT_BUF_SIZE)
        var clientEof = false
        var remoteEof = false
        var clientOutClosed = false
        var remoteOutClosed = false
        var closed = false
        var lastActivityMs: Long = System.currentTimeMillis()

        fun peerOf(ch: SocketChannel): SocketChannel = if (ch === client) remote else client
        fun readBufOf(ch: SocketChannel): ByteBuffer = if (ch === client) c2r else r2c
        fun writeBufOf(ch: SocketChannel): ByteBuffer = if (ch === client) r2c else c2r
        fun isUpload(ch: SocketChannel): Boolean = ch === client
    }

    private val pending = ConcurrentLinkedQueue<RelayPair>()
    private val running = AtomicBoolean(false)
    @Volatile private var selector: Selector? = null
    @Volatile private var worker: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val sel = Selector.open()
        selector = sel
        worker = Thread({
            Log.i(TAG, "NIO TCP relay selector started")
            try {
                runLoop(sel)
            } catch (t: Throwable) {
                Log.e(TAG, "NIO relay loop error: ${t.message}", t)
            } finally {
                running.set(false)
                closeAll(sel)
                Log.i(TAG, "NIO TCP relay selector stopped")
            }
        }, "NetTunnel-NioRelay").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        selector?.wakeup()
        worker = null
        selector = null
    }

    fun submit(client: SocketChannel, remote: SocketChannel, epoch: Long) {
        if (!running.get()) start()
        client.configureBlocking(false)
        remote.configureBlocking(false)
        pending.offer(RelayPair(client, remote, epoch))
        selector?.wakeup()
    }

    private fun runLoop(sel: Selector) {
        var lastSweepMs = System.currentTimeMillis()
        while (running.get()) {
            drainPending(sel)
            val ready = sel.select(500L)
            val now = System.currentTimeMillis()
            if (ready > 0) {
                val iter = sel.selectedKeys().iterator()
                while (iter.hasNext()) {
                    val key = iter.next()
                    iter.remove()
                    if (!key.isValid) continue

                    val pair = key.attachment() as? RelayPair ?: continue
                    if (pair.closed) continue
                    val ch = key.channel() as? SocketChannel ?: continue

                    try {
                        if (key.isReadable) {
                            handleRead(sel, pair, ch)
                        }
                        if (!pair.closed && key.isValid && key.isWritable) {
                            handleWrite(sel, pair, ch)
                        }
                    } catch (_: IOException) {
                        closePair(pair)
                    }
                }
            }
            if (now - lastSweepMs >= SWEEP_INTERVAL_MS) {
                lastSweepMs = now
                sweepIdlePairs(sel, now)
            }
        }
    }

    private fun sweepIdlePairs(sel: Selector, now: Long) {
        val stale = ArrayList<RelayPair>()
        for (key in sel.keys()) {
            val pair = key.attachment() as? RelayPair ?: continue
            if (pair.closed) continue
            val idleMs = now - pair.lastActivityMs
            val halfClosed = pair.clientEof || pair.remoteEof || pair.clientOutClosed || pair.remoteOutClosed
            val limit = if (halfClosed) HALF_CLOSE_TIMEOUT_MS else IDLE_TIMEOUT_MS
            if (idleMs >= limit) {
                stale.add(pair)
            }
        }
        for (pair in stale) {
            closePair(pair)
        }
    }

    private fun drainPending(sel: Selector) {
        while (true) {
            val pair = pending.poll() ?: break
            try {
                pair.client.register(sel, SelectionKey.OP_READ, pair)
                pair.remote.register(sel, SelectionKey.OP_READ, pair)
            } catch (_: IOException) {
                closePair(pair)
            }
        }
    }

    private fun handleRead(sel: Selector, pair: RelayPair, src: SocketChannel) {
        val dst = pair.peerOf(src)
        val buf = pair.readBufOf(src)
        val read = src.read(buf)

        if (read == -1) {
            if (src === pair.client) pair.clientEof = true else pair.remoteEof = true
            removeInterest(sel, src, SelectionKey.OP_READ)
            if (buf.position() == 0) {
                shutdownOutput(pair, dst)
            }
            checkDone(pair)
            return
        }

        if (read > 0) {
            pair.lastActivityMs = System.currentTimeMillis()
            if (pair.isUpload(src)) {
                TunnelStats.totalTxBytes.addAndGet(read.toLong())
            } else {
                BandwidthPacer.acquire(read)
                TunnelStats.totalRxBytes.addAndGet(read.toLong())
            }
            // Try immediate write to avoid extra selector wakeup when dst buffer has room.
            flushBuffer(sel, pair, dst, buf)
            if (buf.position() >= DIRECT_BUF_SIZE) {
                // Backpressure: pause reading until dst drains.
                removeInterest(sel, src, SelectionKey.OP_READ)
            }
        }
    }

    private fun handleWrite(sel: Selector, pair: RelayPair, dst: SocketChannel) {
        val src = pair.peerOf(dst)
        val buf = pair.writeBufOf(dst)
        flushBuffer(sel, pair, dst, buf)
        val srcEof = if (src === pair.client) pair.clientEof else pair.remoteEof
        if (buf.position() == 0) {
            if (srcEof) {
                shutdownOutput(pair, dst)
                checkDone(pair)
            } else {
                addInterest(sel, src, SelectionKey.OP_READ)
            }
        }
    }

    private fun flushBuffer(sel: Selector, pair: RelayPair, dst: SocketChannel, buf: ByteBuffer) {
        buf.flip()
        var written = 0
        try {
            if (buf.hasRemaining()) {
                written = dst.write(buf)
            }
        } finally {
            buf.compact()
        }
        if (written > 0) {
            pair.lastActivityMs = System.currentTimeMillis()
        }
        if (buf.position() > 0) {
            addInterest(sel, dst, SelectionKey.OP_WRITE)
        } else {
            removeInterest(sel, dst, SelectionKey.OP_WRITE)
            val src = pair.peerOf(dst)
            val srcEof = if (src === pair.client) pair.clientEof else pair.remoteEof
            if (srcEof) {
                shutdownOutput(pair, dst)
                checkDone(pair)
            }
        }
    }

    private fun shutdownOutput(pair: RelayPair, dst: SocketChannel) {
        if (dst === pair.client && !pair.clientOutClosed) {
            pair.clientOutClosed = true
            runCatching { dst.shutdownOutput() }
        } else if (dst === pair.remote && !pair.remoteOutClosed) {
            pair.remoteOutClosed = true
            runCatching { dst.shutdownOutput() }
        }
    }

    private fun checkDone(pair: RelayPair) {
        if ((pair.clientEof && pair.remoteEof) || (pair.clientOutClosed && pair.remoteOutClosed)) {
            closePair(pair)
        }
    }

    private fun addInterest(sel: Selector, ch: SocketChannel, op: Int) {
        val key = ch.keyFor(sel) ?: return
        if (key.isValid) {
            key.interestOps(key.interestOps() or op)
        }
    }

    private fun removeInterest(sel: Selector, ch: SocketChannel, op: Int) {
        val key = ch.keyFor(sel) ?: return
        if (key.isValid) {
            key.interestOps(key.interestOps() and op.inv())
        }
    }

    private fun closePair(pair: RelayPair) {
        if (pair.closed) return
        pair.closed = true
        runCatching { pair.client.close() }
        runCatching { pair.remote.close() }
        TunnelStats.decrementTcp(pair.epoch)
    }

    private fun closeAll(sel: Selector) {
        val pairs = HashSet<RelayPair>()
        for (key in sel.keys()) {
            (key.attachment() as? RelayPair)?.let { pairs.add(it) }
        }
        while (true) {
            val p = pending.poll() ?: break
            pairs.add(p)
        }
        for (p in pairs) {
            closePair(p)
        }
        runCatching { sel.close() }
    }
}
