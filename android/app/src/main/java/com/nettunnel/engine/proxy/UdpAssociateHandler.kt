package com.nettunnel.engine.proxy

import com.nettunnel.engine.network.NetworkBinder
import com.nettunnel.engine.stats.TunnelStats
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Standard RFC 1928 UDP ASSOCIATE handler (`CMD 0x03`).
 * Useful for WiFi Direct or LAN connections where raw UDP sockets are reachable.
 */
object UdpAssociateHandler {

    private const val MAX_UDP_PACKET = 65_535
    private const val IDLE_TIMEOUT_MS = 60_000

    suspend fun handle(
        clientSocket: Socket,
        clientOut: OutputStream,
        networkBinder: NetworkBinder
    ) {
        val localRelay = DatagramSocket(0)
        val remoteRelay = DatagramSocket(0)
        try {
            localRelay.soTimeout = IDLE_TIMEOUT_MS
            remoteRelay.soTimeout = IDLE_TIMEOUT_MS
            networkBinder.bindDatagramSocket(remoteRelay)
        } catch (_: IOException) {
            runCatching { localRelay.close() }
            runCatching { remoteRelay.close() }
            runCatching { Socks5Protocol.sendReply(clientOut, Socks5Protocol.REP_GENERAL_FAILURE) }
            return
        }

        val epoch = TunnelStats.incrementUdp()
        try {
            Socks5Protocol.sendReply(
                clientOut,
                Socks5Protocol.REP_SUCCESS,
                clientSocket.localAddress,
                localRelay.localPort
            )

            val clientAddr = AtomicReference<InetAddress?>(null)
            val clientPort = AtomicInteger(0)

            coroutineScope {
                // Keepalive monitor: when control TCP closes, close UDP relay.
                val controlWatch = async {
                    val b = ByteArray(16)
                    try {
                        while (clientSocket.getInputStream().read(b) != -1) {
                            // Drain control channel
                        }
                    } catch (_: IOException) {
                        // Control closed
                    } finally {
                        runCatching { localRelay.close() }
                        runCatching { remoteRelay.close() }
                    }
                }

                val clientToRemote = async {
                    val buf = ByteArray(MAX_UDP_PACKET)
                    val packet = DatagramPacket(buf, buf.size)
                    try {
                        while (!localRelay.isClosed && !remoteRelay.isClosed) {
                            packet.length = buf.size
                            try {
                                localRelay.receive(packet)
                            } catch (_: SocketTimeoutException) {
                                break
                            }

                            val len = packet.length
                            if (len < 10) continue
                            // RFC 1928: RSV(2) + FRAG(1) + ATYP(1) + DST.ADDR + DST.PORT + DATA
                            if (buf[2].toInt() != 0x00) continue // Fragmentation not supported.

                            clientAddr.set(packet.address)
                            clientPort.set(packet.port)

                            val dis = DataInputStream(ByteArrayInputStream(buf, 3, len - 3))
                            val atyp = dis.readUnsignedByte()
                            val dst = Socks5Protocol.readAddress(dis, atyp)
                            val hdrSize = 3 + Socks5Protocol.addressHeaderLength(atyp, dst.rawAddressBytes)
                            val payloadLen = len - hdrSize
                            if (payloadLen <= 0) continue

                            val targetAddr = networkBinder.resolveHost(dst.host)
                            val outPacket = DatagramPacket(buf, hdrSize, payloadLen, targetAddr, dst.port)
                            remoteRelay.send(outPacket)
                            TunnelStats.totalTxBytes.addAndGet(payloadLen.toLong())
                        }
                    } catch (_: IOException) {
                        // Closed
                    }
                }

                val remoteToClient = async {
                    val recvBuf = ByteArray(MAX_UDP_PACKET)
                    val outBuf = ByteArray(32 + MAX_UDP_PACKET)
                    val packet = DatagramPacket(recvBuf, recvBuf.size)
                    try {
                        while (!localRelay.isClosed && !remoteRelay.isClosed) {
                            packet.length = recvBuf.size
                            try {
                                remoteRelay.receive(packet)
                            } catch (_: SocketTimeoutException) {
                                break
                            }

                            val dstClient = clientAddr.get() ?: continue
                            val srcAddr = packet.address ?: continue
                            val payloadLen = packet.length

                            outBuf[0] = 0x00
                            outBuf[1] = 0x00
                            outBuf[2] = 0x00
                            val hdrEnd = Socks5Protocol.writeAddress(outBuf, 3, srcAddr, packet.port)
                            System.arraycopy(recvBuf, 0, outBuf, hdrEnd, payloadLen)

                            val outPacket = DatagramPacket(outBuf, hdrEnd + payloadLen, dstClient, clientPort.get())
                            localRelay.send(outPacket)
                            TunnelStats.totalRxBytes.addAndGet(payloadLen.toLong())
                        }
                    } catch (_: IOException) {
                        // Closed
                    }
                }

                controlWatch.await()
                clientToRemote.await()
                remoteToClient.await()
            }
        } finally {
            TunnelStats.decrementUdp(epoch)
            runCatching { localRelay.close() }
            runCatching { remoteRelay.close() }
        }
    }
}
