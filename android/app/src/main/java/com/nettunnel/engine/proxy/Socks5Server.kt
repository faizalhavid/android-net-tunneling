package com.nettunnel.engine.proxy

import android.util.Log
import com.nettunnel.engine.network.NetworkBinder
import com.nettunnel.engine.stats.TunnelStats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.ServerSocketChannel
import java.util.concurrent.Executors
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class Socks5Server(
    private val port: Int,
    private val networkBinder: NetworkBinder
) {
    private var serverChannel: ServerSocketChannel? = null
    private var serverSocket: ServerSocket? = null
    private var executor: ThreadPoolExecutor? = null
    private var scope: CoroutineScope? = null
    private var acceptJob: Job? = null

    fun start() {
        if (acceptJob?.isActive == true) return

        val ch = ServerSocketChannel.open()
        val srv = ch.socket()
        try {
            srv.reuseAddress = true
            srv.receiveBufferSize = 512 * 1024
            srv.bind(InetSocketAddress("0.0.0.0", port), 128)
        } catch (e: IOException) {
            runCatching { ch.close() }
            throw e
        }
        serverChannel = ch
        serverSocket = srv
        TunnelStats.listenPort = port
        TunnelStats.isRunning = true
        NioTcpRelayEngine.start()

        // Dedicated pool avoids starving Dispatchers.IO (capped at 64 threads!)
        // when browser/YouTube/games open dozens of concurrent TCP + UDP-in-TCP streams.
        val threadIdx = AtomicInteger(1)
        val pool = ThreadPoolExecutor(
            16,
            512,
            30L,
            TimeUnit.SECONDS,
            SynchronousQueue(),
            { runnable ->
                Thread(runnable, "NetTunnel-IO-${threadIdx.getAndIncrement()}").apply {
                    isDaemon = true
                }
            },
            ThreadPoolExecutor.CallerRunsPolicy()
        )
        executor = pool
        val dispatcher = pool.asCoroutineDispatcher()
        val srvScope = CoroutineScope(SupervisorJob() + dispatcher)
        scope = srvScope

        val acceptExec = Executors.newSingleThreadExecutor { r ->
            Thread(r, "NetTunnel-Accept").apply { isDaemon = true }
        }
        val acceptDispatcher = acceptExec.asCoroutineDispatcher()

        acceptJob = srvScope.launch(acceptDispatcher) {
            Log.i(TAG, "SOCKS5 server listening on 0.0.0.0:$port (NIO TCP relay enabled)")
            try {
                while (isActive && ch.isOpen) {
                    val clientCh = try {
                        ch.accept()
                    } catch (_: IOException) {
                        if (!ch.isOpen) break
                        continue
                    }
                    srvScope.launch(dispatcher) {
                        handleClient(clientCh.socket())
                    }
                }
            } finally {
                runCatching { acceptExec.shutdownNow() }
            }
        }
    }

    fun stop() {
        TunnelStats.isRunning = false
        NioTcpRelayEngine.stop()
        runCatching { serverChannel?.close() }
        runCatching { serverSocket?.close() }
        serverChannel = null
        serverSocket = null
        scope?.cancel()
        scope = null
        acceptJob = null
        runCatching { executor?.shutdownNow() }
        executor = null
    }

    private suspend fun handleClient(client: Socket) {
        var handedOffToNio = false
        try {
            client.tcpNoDelay = true
            client.receiveBufferSize = 512 * 1024
            client.sendBufferSize = 512 * 1024
            client.soTimeout = 30_000

            val input = DataInputStream(client.getInputStream())
            val output = BufferedOutputStream(client.getOutputStream(), 16 * 1024)

            // 1. Greeting / Auth negotiation
            val ver = input.readUnsignedByte()
            if (ver != Socks5Protocol.VERSION) return

            val nMethods = input.readUnsignedByte()
            val methods = ByteArray(nMethods)
            input.readFully(methods)

            val supportsNoAuth = methods.any { (it.toInt() and 0xFF) == Socks5Protocol.AUTH_NO_AUTH }
            if (!supportsNoAuth) {
                output.write(byteArrayOf(Socks5Protocol.VERSION.toByte(), Socks5Protocol.AUTH_NO_ACCEPTABLE.toByte()))
                output.flush()
                return
            }

            output.write(byteArrayOf(Socks5Protocol.VERSION.toByte(), Socks5Protocol.AUTH_NO_AUTH.toByte()))
            output.flush()

            // 2. Request
            val reqVer = input.readUnsignedByte()
            val cmd = input.readUnsignedByte()
            input.readUnsignedByte() // RSV
            val atyp = input.readUnsignedByte()
            if (reqVer != Socks5Protocol.VERSION) return

            val target = try {
                Socks5Protocol.readAddress(input, atyp)
            } catch (_: IOException) {
                Socks5Protocol.sendReply(output, Socks5Protocol.REP_ADDRESS_TYPE_NOT_SUPPORTED)
                return
            }

            // Remove read timeout during long-lived tunnel relay (UDP handlers manage their own 60s idle timeout).
            client.soTimeout = 0

            when (cmd) {
                Socks5Protocol.CMD_CONNECT -> {
                    if (TunnelStats.activeTcp.get() >= MAX_TCP_SESSIONS) {
                        TunnelStats.failedConnects.incrementAndGet()
                        Socks5Protocol.sendReply(output, Socks5Protocol.REP_GENERAL_FAILURE)
                        return
                    }
                    handedOffToNio = TcpRelayHandler.handle(client, output, target, networkBinder)
                }

                Socks5Protocol.CMD_FWD_UDP -> {
                    if (TunnelStats.activeUdp.get() >= MAX_UDP_SESSIONS) {
                        TunnelStats.failedConnects.incrementAndGet()
                        Socks5Protocol.sendReply(output, Socks5Protocol.REP_GENERAL_FAILURE)
                        return
                    }
                    // hev-socks5-tunnel UDP-in-TCP mode (`udp: 'tcp'`) over `adb forward`.
                    UdpInTcpHandler.handle(input, output, client, networkBinder)
                }

                Socks5Protocol.CMD_UDP_ASSOCIATE -> {
                    if (TunnelStats.activeUdp.get() >= MAX_UDP_SESSIONS) {
                        TunnelStats.failedConnects.incrementAndGet()
                        Socks5Protocol.sendReply(output, Socks5Protocol.REP_GENERAL_FAILURE)
                        return
                    }
                    UdpAssociateHandler.handle(client, output, networkBinder)
                }

                else -> {
                    Socks5Protocol.sendReply(output, Socks5Protocol.REP_COMMAND_NOT_SUPPORTED)
                }
            }
        } catch (_: IOException) {
            // Client disconnected abruptly during handshake.
        } finally {
            if (!handedOffToNio) {
                runCatching { client.close() }
            }
        }
    }

    companion object {
        private const val TAG = "Socks5Server"
        private const val MAX_TCP_SESSIONS = 128
        private const val MAX_UDP_SESSIONS = 128
    }
}
