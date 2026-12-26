package com.nettunnel.engine.proxy

import com.nettunnel.engine.network.NetworkBinder
import com.nettunnel.engine.stats.TunnelStats
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException

object TcpRelayHandler {

    private const val SOCKET_BUF_SIZE = 512 * 1024
    private const val CONNECT_TIMEOUT_MS = 10_000

    suspend fun handle(
        clientSocket: Socket,
        clientOut: OutputStream,
        target: SocksAddress,
        networkBinder: NetworkBinder
    ) {
        val remote = Socket()
        try {
            remote.tcpNoDelay = true
            remote.keepAlive = true
            remote.receiveBufferSize = SOCKET_BUF_SIZE
            remote.sendBufferSize = SOCKET_BUF_SIZE
            networkBinder.bindSocket(remote)

            val resolved = networkBinder.resolveHost(target.host)
            remote.connect(InetSocketAddress(resolved, target.port), CONNECT_TIMEOUT_MS)
        } catch (e: IOException) {
            TunnelStats.failedConnects.incrementAndGet()
            runCatching { remote.close() }
            val rep = when (e) {
                is SocketException -> Socks5Protocol.REP_NETWORK_UNREACHABLE
                else -> Socks5Protocol.REP_HOST_UNREACHABLE
            }
            runCatching { Socks5Protocol.sendReply(clientOut, rep) }
            return
        }

        val epoch = TunnelStats.incrementTcp()
        try {
            Socks5Protocol.sendReply(
                clientOut,
                Socks5Protocol.REP_SUCCESS,
                remote.localAddress,
                remote.localPort
            )

            // Inherit the parent Socks5Server's high-concurrency pool instead of Dispatchers.IO.
            coroutineScope {
                val up = async {
                    pump(clientSocket, remote, isUpload = true)
                    runCatching { remote.shutdownOutput() }
                }
                val down = async {
                    pump(remote, clientSocket, isUpload = false)
                    runCatching { clientSocket.shutdownOutput() }
                }
                up.await()
                down.await()
            }
        } finally {
            TunnelStats.decrementTcp(epoch)
            runCatching { remote.close() }
        }
    }

    private fun pump(src: Socket, dst: Socket, isUpload: Boolean) {
        val buffer = BufferPool.borrow()
        try {
            val input = src.getInputStream()
            val output = dst.getOutputStream()
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                if (!isUpload) {
                    BandwidthPacer.acquire(read)
                }
                output.write(buffer, 0, read)
                if (isUpload) {
                    TunnelStats.totalTxBytes.addAndGet(read.toLong())
                } else {
                    TunnelStats.totalRxBytes.addAndGet(read.toLong())
                }
            }
        } catch (_: IOException) {
            // Normal teardown when either peer closes or resets.
        } finally {
            BufferPool.release(buffer)
        }
    }
}
