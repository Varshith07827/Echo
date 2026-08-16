package com.echo.audio.util

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import android.graphics.Bitmap
import android.graphics.Color
import com.echo.audio.core.EchoLog
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * Renders a URL as a QR code bitmap.
 *
 * ZXing's `core` artifact is used alone — not `zxing-android-embedded` — because
 * Echo only ever *encodes*. The core writer produces a bit matrix with no
 * Android dependencies, no camera permission and no scanner Activity, and we
 * rasterise it ourselves in a dozen lines.
 */
object QrCodeGenerator {

    private const val TAG = "Qr"

    /** Rendered size in pixels. Generous, so it stays crisp when scaled up. */
    private const val SIZE_PX = 512

    /** Quiet-zone width in modules. The spec's minimum is 4. */
    private const val MARGIN_MODULES = 1

    /**
     * Encodes [content] as a QR bitmap, or returns `null` if encoding fails.
     *
     * @param foreground ARGB colour for dark modules.
     * @param background ARGB colour for light modules.
     */
    fun encode(
        content: String,
        foreground: Int = Color.BLACK,
        background: Int = Color.WHITE,
    ): ImageBitmap? = runCatching {
        val hints = mapOf(
            // A LAN URL is ~25 characters, far inside even the highest
            // correction level's budget, so take the most robust setting: the
            // code is scanned off a glossy phone screen, often at an angle.
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.H,
            EncodeHintType.MARGIN to MARGIN_MODULES,
            EncodeHintType.CHARACTER_SET to "UTF-8",
        )

        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, SIZE_PX, SIZE_PX, hints)
        val width = matrix.width
        val height = matrix.height

        // One setPixels call rather than width*height setPixel calls: the latter
        // is roughly two orders of magnitude slower for a 512² bitmap.
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            val rowOffset = y * width
            for (x in 0 until width) {
                pixels[rowOffset + x] = if (matrix[x, y]) foreground else background
            }
        }

        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            .apply { setPixels(pixels, 0, width, 0, 0, width, height) }
            .asImageBitmap()
    }.onFailure {
        EchoLog.w(TAG, "Failed to encode QR for '$content'", it)
    }.getOrNull()
}
