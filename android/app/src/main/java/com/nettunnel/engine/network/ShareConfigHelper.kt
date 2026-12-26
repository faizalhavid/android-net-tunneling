package com.nettunnel.engine.network

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/**
 * Generates standard QR payloads for cross-platform clients (Android / iOS / Windows / Linux).
 */
object ShareConfigHelper {

    fun buildWifiQrPayload(ssid: String, passphrase: String): String {
        val escSsid = escapeWifiField(ssid)
        val escPass = escapeWifiField(passphrase)
        return "WIFI:T:WPA;S:$escSsid;P:$escPass;;"
    }

    fun buildSocksUri(host: String, port: Int, tag: String = "NetTunnel"): String =
        "socks://$host:$port#$tag"

    fun generateQrBitmap(content: String, sizePx: Int = 512): Bitmap {
        val hints = mapOf(
            EncodeHintType.MARGIN to 1,
            EncodeHintType.CHARACTER_SET to "UTF-8"
        )
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        for (y in 0 until sizePx) {
            for (x in 0 until sizePx) {
                bmp.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
            }
        }
        return bmp
    }

    private fun escapeWifiField(value: String): String =
        value.replace("\\", "\\\\")
            .replace(";", "\\;")
            .replace(",", "\\,")
            .replace(":", "\\:")
}
