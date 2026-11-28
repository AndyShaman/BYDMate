package com.bydmate.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import io.nayuki.qrcodegen.QrCode as NayukiQrCode

private const val QR_QUIET_ZONE_MODULES = 4

/**
 * Renders [text] as a scannable QR code (ECC medium, 4-module white quiet zone) on a [Canvas].
 * Sized by [modifier]; callers on the car screen should give it at least 200 dp.
 */
@Composable
fun QrCode(
    text: String,
    modifier: Modifier = Modifier,
) {
    val qr = remember(text) {
        NayukiQrCode.encodeText(text, NayukiQrCode.Ecc.MEDIUM)
    }
    Canvas(modifier = modifier.clip(RoundedCornerShape(12.dp))) {
        val side = minOf(size.width, size.height)
        val originX = (size.width - side) / 2f
        val originY = (size.height - side) / 2f
        drawRect(
            color = Color.White,
            topLeft = Offset(originX, originY),
            size = Size(side, side),
        )
        val totalModules = qr.size + QR_QUIET_ZONE_MODULES * 2
        val modulePx = side / totalModules
        for (y in 0 until qr.size) {
            val top = originY + (y + QR_QUIET_ZONE_MODULES) * modulePx
            val bottom = originY + (y + QR_QUIET_ZONE_MODULES + 1) * modulePx
            val moduleH = bottom - top
            for (x in 0 until qr.size) {
                if (qr.getModule(x, y)) {
                    val left = originX + (x + QR_QUIET_ZONE_MODULES) * modulePx
                    val right = originX + (x + QR_QUIET_ZONE_MODULES + 1) * modulePx
                    drawRect(
                        color = Color.Black,
                        topLeft = Offset(left, top),
                        size = Size(right - left, moduleH),
                    )
                }
            }
        }
    }
}
