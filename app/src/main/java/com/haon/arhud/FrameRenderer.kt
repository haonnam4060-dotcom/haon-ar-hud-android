package com.haon.arhud

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface

/**
 * Renders Korean (and any other script Android can draw) into a 128x64 1-bit frame
 * for the SSD1306 OLED, then converts it to the 1024-byte page layout the ESP32 expects:
 *   byte index = page * 128 + x   (page = y / 8)
 *   bit  (y % 8), LSB = top row of the page
 */
object FrameRenderer {

    const val WIDTH = HudProtocol.FRAME_WIDTH
    const val HEIGHT = HudProtocol.FRAME_HEIGHT
    const val FRAME_BYTES = HudProtocol.FRAME_BYTES

    /** Pinned memo screen: inverted "NOTE" banner + auto-sized wrapped bold text. */
    fun renderNote(rawText: String): Bitmap {
        val bmp = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.BLACK)

        val text = rawText.trim().ifEmpty { "NO NOTE" }

        // ---- inverted top banner ----
        val bar = Paint()
        bar.color = Color.WHITE
        bar.style = Paint.Style.FILL
        bar.isAntiAlias = false
        c.drawRect(0f, 0f, WIDTH.toFloat(), 13f, bar)

        val banner = Paint()
        banner.color = Color.BLACK
        banner.textSize = 11f
        banner.typeface = Typeface.DEFAULT_BOLD
        banner.isAntiAlias = true
        c.drawText("NOTE", 4f, 10.5f, banner)

        // ---- body: x 3..125, y 16..63 ----
        val boxTop = 16f
        val boxBottom = 63f
        val boxLeft = 3f
        val boxMaxW = WIDTH - 6f
        val boxH = boxBottom - boxTop

        val sizes = floatArrayOf(18f, 16f, 14f, 12f, 11f, 10f, 9f)
        var chosen: Paint? = null
        var lines: List<String> = emptyList()
        var lineH = 11f

        for (sz in sizes) {
            val p = bodyPaintFor(sz)
            val wrapped = wrap(text, p, boxMaxW)
            val lh = sz + 2f
            if (wrapped.isNotEmpty() && wrapped.size * lh <= boxH) {
                chosen = p
                lines = wrapped
                lineH = lh
                break
            }
        }
        if (chosen == null) {
            // Even the smallest size overflows: draw as many lines as fit and end with ".."
            val p = bodyPaintFor(9f)
            val lh = 11f
            val maxLines = (boxH / lh).toInt().coerceAtLeast(1)
            val wrapped = wrap(text, p, boxMaxW)
            chosen = p
            lineH = lh
            if (wrapped.size > maxLines) {
                val cut = wrapped.take(maxLines).toMutableList()
                var last = cut[maxLines - 1]
                while (last.isNotEmpty() && p.measureText(last + "..") > boxMaxW) last = last.dropLast(1)
                cut[maxLines - 1] = last + ".."
                lines = cut
            } else {
                lines = wrapped
            }
        }

        val paint = chosen ?: bodyPaintFor(9f)
        val totalH = lines.size * lineH
        var y = boxTop + (boxH - totalH) / 2f + paint.textSize
        for (ln in lines) {
            c.drawText(ln, boxLeft, y, paint)
            y += lineH
        }
        return bmp
    }

    private fun bodyPaintFor(size: Float): Paint {
        val p = Paint()
        p.color = Color.WHITE
        p.textSize = size
        p.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        p.isAntiAlias = true
        return p
    }

    /** Character-level wrap (Korean breaks anywhere); respects explicit newlines. */
    private fun wrap(text: String, paint: Paint, maxWidth: Float): List<String> {
        val out = ArrayList<String>()
        for (rawPara in text.split('\n')) {
            val para = rawPara.trim()
            if (para.isEmpty()) {
                if (out.isNotEmpty()) out.add("")
                continue
            }
            var line = StringBuilder()
            for (ch in para) {
                val candidate = line.toString() + ch
                if (paint.measureText(candidate) <= maxWidth) {
                    line.append(ch)
                } else {
                    if (line.isNotEmpty()) out.add(line.toString())
                    line = StringBuilder()
                    line.append(ch)
                }
            }
            if (line.isNotEmpty()) out.add(line.toString())
        }
        while (out.isNotEmpty() && out.last().isEmpty()) out.removeAt(out.size - 1)
        return out
    }

    /** Convert a rendered 128x64 bitmap to the SSD1306 page buffer (1024 bytes). */
    fun toSsd1306PageBuffer(bmp: Bitmap): ByteArray {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val fb = ByteArray(FRAME_BYTES)
        for (y in 0 until h) {
            if (y >= HEIGHT) break
            for (x in 0 until w) {
                if (x >= WIDTH) break
                val c = px[y * w + x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val lum = (r * 30 + g * 59 + b * 11) / 100
                if (lum >= 96) {
                    val idx = (y / 8) * WIDTH + x
                    val cur = fb[idx].toInt() and 0xFF
                    fb[idx] = (cur or (1 shl (y % 8))).toByte()
                }
            }
        }
        return fb
    }
}
