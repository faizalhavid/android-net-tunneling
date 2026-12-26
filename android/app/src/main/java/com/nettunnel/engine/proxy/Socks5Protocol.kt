package com.nettunnel.engine.proxy

import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.charset.StandardCharsets

data class SocksAddress(
    val host: String,
    val port: Int,
    val atyp: Int,
    val rawAddressBytes: ByteArray
)

object Socks5Protocol {
    const val VERSION: Int = 0x05

    // Auth methods
    const val AUTH_NO_AUTH: Int = 0x00
    const val AUTH_NO_ACCEPTABLE: Int = 0xFF

    // Commands
    const val CMD_CONNECT: Int = 0x01
    const val CMD_BIND: Int = 0x02
    const val CMD_UDP_ASSOCIATE: Int = 0x03
    /** Proprietary extension used by hev-socks5-tunnel when `udp: 'tcp'`. */
    const val CMD_FWD_UDP: Int = 0x05

    // Address types
    const val ATYP_IPV4: Int = 0x01
    const val ATYP_DOMAIN: Int = 0x03
    const val ATYP_IPV6: Int = 0x04

    // Reply codes
    const val REP_SUCCESS: Int = 0x00
    const val REP_GENERAL_FAILURE: Int = 0x01
    const val REP_NETWORK_UNREACHABLE: Int = 0x03
    const val REP_HOST_UNREACHABLE: Int = 0x04
    const val REP_CONNECTION_REFUSED: Int = 0x05
    const val REP_COMMAND_NOT_SUPPORTED: Int = 0x07
    const val REP_ADDRESS_TYPE_NOT_SUPPORTED: Int = 0x08

    fun readAddress(input: DataInputStream, atyp: Int): SocksAddress {
        val rawAddr: ByteArray
        val host: String
        when (atyp) {
            ATYP_IPV4 -> {
                rawAddr = ByteArray(4)
                input.readFully(rawAddr)
                host = InetAddress.getByAddress(rawAddr).hostAddress ?: "0.0.0.0"
            }

            ATYP_DOMAIN -> {
                val len = input.readUnsignedByte()
                rawAddr = ByteArray(1 + len)
                rawAddr[0] = len.toByte()
                input.readFully(rawAddr, 1, len)
                host = String(rawAddr, 1, len, StandardCharsets.US_ASCII)
            }

            ATYP_IPV6 -> {
                rawAddr = ByteArray(16)
                input.readFully(rawAddr)
                host = InetAddress.getByAddress(rawAddr).hostAddress ?: "::"
            }

            else -> throw IOException("Unsupported ATYP: 0x${atyp.toString(16)}")
        }
        val port = input.readUnsignedShort()
        return SocksAddress(host = host, port = port, atyp = atyp, rawAddressBytes = rawAddr)
    }

    fun addressHeaderLength(atyp: Int, rawAddressBytes: ByteArray): Int =
        1 + rawAddressBytes.size + 2

    fun writeAddress(output: ByteArray, offset: Int, addr: InetAddress, port: Int): Int {
        var pos = offset
        when (addr) {
            is Inet4Address -> {
                output[pos++] = ATYP_IPV4.toByte()
                System.arraycopy(addr.address, 0, output, pos, 4)
                pos += 4
            }

            is Inet6Address -> {
                output[pos++] = ATYP_IPV6.toByte()
                System.arraycopy(addr.address, 0, output, pos, 16)
                pos += 16
            }

            else -> {
                val bytes = addr.address
                output[pos++] = if (bytes.size == 16) ATYP_IPV6.toByte() else ATYP_IPV4.toByte()
                System.arraycopy(bytes, 0, output, pos, bytes.size)
                pos += bytes.size
            }
        }
        output[pos++] = ((port ushr 8) and 0xFF).toByte()
        output[pos++] = (port and 0xFF).toByte()
        return pos
    }

    fun sendReply(
        output: OutputStream,
        rep: Int,
        bindAddress: InetAddress? = null,
        bindPort: Int = 0
    ) {
        val addr = bindAddress ?: InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0))
        val addrBytes = addr.address
        val atyp = if (addrBytes.size == 16) ATYP_IPV6 else ATYP_IPV4
        val reply = ByteArray(6 + addrBytes.size)
        reply[0] = VERSION.toByte()
        reply[1] = rep.toByte()
        reply[2] = 0x00
        reply[3] = atyp.toByte()
        System.arraycopy(addrBytes, 0, reply, 4, addrBytes.size)
        reply[4 + addrBytes.size] = ((bindPort ushr 8) and 0xFF).toByte()
        reply[5 + addrBytes.size] = (bindPort and 0xFF).toByte()
        output.write(reply)
        output.flush()
    }
}
