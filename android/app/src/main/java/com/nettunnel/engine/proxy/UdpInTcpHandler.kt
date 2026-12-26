package com.nettunnel.engine.proxy

import com.nettunnel.engine.network.NetworkBinder
import com.nettunnel.engine.stats.TunnelStats
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap

/**
 * Implements `hev-socks5-tunnel` UDP-in-TCP framing (`CMD 0x05` / FWD_UDP).
 *
 * Frame layout over the TCP stream:
 * +--------+--------+------+----------+----------+----------+
 * | DATLEN | HDRLEN | ATYP | DST.ADDR | DST.PORT |   DATA   |
 * +--------+--------+------+----------+----------+----------+
 * |   2    |   1    |  1   | Variable |    2     | Variable |
 * +--------+--------+------+----------+----------+----------+
 *
 * DATLEN: uint16 big-endian length of DATA payload.
 * HDRLEN: uint8 total header length from DATLEN through DST.PORT (inclusive).
 */
object UdpInTcpHandler {

    private const val MAX_UDP_PACKET = 65_535
    private const val UDP_BUF_SIZE = 512 * 1024
    private const val IDLE_TIMEOUT_MS = 30_000
    private const val HEADER_PREFIX_SIZE = 3 // DATLEN (2) + HDRLEN (1)
    private const val DNS_CACHE_TTL_MS = 5 * 60_000L
    private const val DNS_CACHE_MAX_ENTRIES = 256

    private data class CachedDns(val address: InetAddress, val expiresAtMs: Long)

    suspend fun handle(
        clientIn: DataInputStream,
        clientOut: OutputStream,
        clientSocket: Socket,
        networkBinder: NetworkBinder
    ) {
        val udpSocket = DatagramSocket()
        try {
            udpSocket.receiveBufferSize = UDP_BUF_SIZE
            udpSocket.sendBufferSize = UDP_BUF_SIZE
            udpSocket.soTimeout = IDLE_TIMEOUT_MS
            networkBinder.bindDatagramSocket(udpSocket)
        } catch (e: IOException) {
            runCatching { udpSocket.close() }
            runCatching { Socks5Protocol.sendReply(clientOut, Socks5Protocol.REP_GENERAL_FAILURE) }
            return
        }

        // Bounded TTL DNS cache to avoid blocking lookups without leaking memory.
        val dnsCache = ConcurrentHashMap<String, CachedDns>()
        val epoch = TunnelStats.incrementUdp()

        try {
            Socks5Protocol.sendReply(
                clientOut,
                Socks5Protocol.REP_SUCCESS,
                udpSocket.localAddress,
                udpSocket.localPort
            )

            // Inherit parent Socks5Server's high-concurrency pool instead of Dispatchers.IO.
            coroutineScope {
                val tcpToUdp = async {
                    val payloadBuf = ByteArray(MAX_UDP_PACKET)
                    val outPacket = DatagramPacket(payloadBuf, 0)
                    try {
                        while (!clientSocket.isClosed && !udpSocket.isClosed) {
                            val datLen = try {
                                clientIn.readUnsignedShort()
                            } catch (_: EOFException) {
                                break
                            }
                            val hdrLen = clientIn.readUnsignedByte()
                            if (hdrLen < 4 || datLen > MAX_UDP_PACKET) {
                                break
                            }

                            val atyp = clientIn.readUnsignedByte()
                            val dst = Socks5Protocol.readAddress(clientIn, atyp)

                            // Skip any extended header bytes (if a newer client includes extra fields).
                            val consumedHdr = HEADER_PREFIX_SIZE +
                                Socks5Protocol.addressHeaderLength(atyp, dst.rawAddressBytes)
                            val remainingHdr = hdrLen - consumedHdr
                            if (remainingHdr > 0) {
                                var skipped = 0
                                while (skipped < remainingHdr) {
                                    val s = clientIn.skipBytes(remainingHdr - skipped)
                                    if (s <= 0) throw EOFException("Unexpected EOF skipping header")
                                    skipped += s
                                }
                            }

                            if (datLen > 0) {
                                clientIn.readFully(payloadBuf, 0, datLen)
                                val now = System.currentTimeMillis()
                                val cached = dnsCache[dst.host]
                                val targetAddr = if (cached != null && cached.expiresAtMs > now) {
                                    cached.address
                                } else {
                                    if (dnsCache.size >= DNS_CACHE_MAX_ENTRIES) {
                                        dnsCache.clear()
                                    }
                                    networkBinder.resolveHost(dst.host).also {
                                        dnsCache[dst.host] = CachedDns(it, now + DNS_CACHE_TTL_MS)
                                    }
                                }

                                outPacket.setData(payloadBuf, 0, datLen)
                                outPacket.address = targetAddr
                                outPacket.port = dst.port
                                udpSocket.send(outPacket)
                                TunnelStats.totalTxBytes.addAndGet(datLen.toLong())
                            }
                        }
                    } catch (_: IOException) {
                        // Stream closed or reset.
                    } finally {
                        runCatching { udpSocket.close() }
                    }
                }

                val udpToTcp = async {
                    val recvBuf = ByteArray(MAX_UDP_PACKET)
                    val frameBuf = ByteArray(32 + MAX_UDP_PACKET)
                    val packet = DatagramPacket(recvBuf, recvBuf.size)
                    try {
                        while (!udpSocket.isClosed && !clientSocket.isClosed) {
                            packet.length = recvBuf.size
                            try {
                                udpSocket.receive(packet)
                            } catch (_: SocketTimeoutException) {
                                // Idle timeout reached (60s): close session to avoid descriptor leak.
                                break
                            }

                            val srcAddr = packet.address ?: continue
                            val srcPort = packet.port
                            val dataLen = packet.length

                            // Write header: DATLEN(2) + HDRLEN(1) + ATYP + SRC.ADDR + SRC.PORT
                            val hdrEnd = Socks5Protocol.writeAddress(
                                frameBuf,
                                HEADER_PREFIX_SIZE,
                                srcAddr,
                                srcPort
                            )
                            frameBuf[0] = ((dataLen ushr 8) and 0xFF).toByte()
                            frameBuf[1] = (dataLen and 0xFF).toByte()
                            frameBuf[2] = (hdrEnd and 0xFF).toByte()

                            System.arraycopy(recvBuf, 0, frameBuf, hdrEnd, dataLen)
                            val totalLen = hdrEnd + dataLen

                            synchronized(clientOut) {
                                clientOut.write(frameBuf, 0, totalLen)
                                clientOut.flush()
                            }
                            TunnelStats.totalRxBytes.addAndGet(dataLen.toLong())
                        }
                    } catch (_: IOException) {
                        // Socket closed.
                    } finally {
                        runCatching { clientSocket.close() }
                    }
                }

                tcpToUdp.await()
                udpToTcp.await()
            }
        } finally {
            TunnelStats.decrementUdp(epoch)
            runCatching { udpSocket.close() }
        }
    }
}
