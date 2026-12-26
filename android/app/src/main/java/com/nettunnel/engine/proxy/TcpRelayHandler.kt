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
import java.nio.channels.SocketChannel

object TcpRelayHandler {

    private const val SOCKET_BUF_SIZE = 512 * 1024
    private const val CONNECT_TIMEOUT_MS = 10_000

    /**
     * Connects to the target via a bound [SocketChannel].
     * Returns `true` if ownership of `clientSocket` and the new remote channel
     * was handed off to [NioTcpRelayEngine] (caller must NOT close `clientSocket`).
     */
    suspend fun handle(
        clientSocket: Socket,
        clientOut: OutputStream,
        target: SocksAddress,
        networkBinder: NetworkBinder
    ): Boolean {
        val remoteChannel = SocketChannel.open()
        val remote = remoteChannel.socket()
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
            runCatching { remoteChannel.close() }
            val rep = when (e) {
                is SocketException -> Socks5Protocol.REP_NETWORK_UNREACHABLE
                else -> Socks5Protocol.REP_HOST_UNREACHABLE
            }
            runCatching { Socks5Protocol.sendReply(clientOut, rep) }
            return false
        }

        val clientChannel = clientSocket.channel
        val epoch = TunnelStats.incrementTcp()
        return try {
            Socks5Protocol.sendReply(
                clientOut,
                Socks5Protocol.REP_SUCCESS,
                remote.localAddress,
                remote.localPort
            )

            if (clientChannel != null) {
                NioTcpRelayEngine.submit(clientChannel, remoteChannel, epoch)
                true
            } else {
                // Fallback blocking relay if client socket has no NIO channel attached.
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
                TunnelStats.decrementTcp(epoch)
                runCatching { remoteChannel.close() }
                false
            }
        } catch (_: IOException) {
            TunnelStats.decrementTcp(epoch)
            runCatching { remoteChannel.close() }
            false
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
