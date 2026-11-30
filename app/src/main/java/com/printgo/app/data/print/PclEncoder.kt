package com.printgo.app.data.print

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.io.OutputStream

/** PJL + PCL 5 raster output, understood by nearly every HP-compatible laser printer and many inkjets. */
object PclEncoder {
    private const val ESC = 0x1B

    private fun OutputStream.esc(s: String) { write(ESC); write(s.toByteArray(Charsets.US_ASCII)) }

    fun paperSizeCode(widthMm: Int, heightMm: Int): Int = when {
        kotlin.math.abs(widthMm - 210) <= 3 && kotlin.math.abs(heightMm - 297) <= 3 -> 26  // A4
        kotlin.math.abs(widthMm - 216) <= 3 && kotlin.math.abs(heightMm - 279) <= 3 -> 2   // Letter
        kotlin.math.abs(widthMm - 216) <= 3 && kotlin.math.abs(heightMm - 356) <= 3 -> 3   // Legal
        kotlin.math.abs(widthMm - 148) <= 3 && kotlin.math.abs(heightMm - 210) <= 3 -> 25  // A5
        kotlin.math.abs(widthMm - 297) <= 3 && kotlin.math.abs(heightMm - 420) <= 3 -> 27  // A3
        else -> 26
    }

    fun start(out: OutputStream, copies: Int, duplex: Int, paperCode: Int, jobName: String) {
        out.esc("E")
        out.esc("&l${paperCode}A")
        out.esc("&l0O")
        out.esc("&l0E")   // top margin 0: otherwise raster starts 1/2 inch down and the page bottom is lost
        out.esc("&l0L")   // no perforation skip
        out.esc("&l${copies.coerceIn(1, 99)}X")
        out.esc("&l${duplex}S")   // 0 simplex, 1 long-edge, 2 short-edge
    }

    /**
     * PCL's x = 0 is the left edge of the "logical page", which sits about 1/4 inch in from the paper edge
     * (71 dots at 300 dpi for A-sizes, 75 for US sizes). Skipping that many pixels keeps the printout where
     * the preview shows it instead of shifting it right and cutting off the right edge.
     */
    fun logicalOffset300(widthMm: Int): Int = if (widthMm == 216 || widthMm == 215 || widthMm == 217) 75 else 71

    /** Writes one page as 1-bit (ordered-dither) raster at [dpi]. */
    fun writePage(out: OutputStream, bmp: Bitmap, dpi: Int, leftSkipPx: Int = 0) =
        writePage(out, BitmapRowSource(bmp), dpi, leftSkipPx)

    /**
     * Writes one page as 1-bit (ordered-dither) raster at [dpi], a row at a time from [src] (no whole-page bitmap).
     * Rows use PCL compression mode 2 (TIFF PackBits, understood by every PCL 5 LaserJet): trailing white is
     * dropped and an all-white row costs only its row command. A text page shrinks from about 1 MB to a few
     * tens of KB, so the printer gets the job much faster and starts printing sooner.
     */
    fun writePage(out: OutputStream, src: RowSource, dpi: Int, leftSkipPx: Int = 0) {
        out.esc("*t${dpi}R")
        out.esc("*r0F")
        out.esc("*p0x0Y")
        val w = src.width
        val skip = leftSkipPx.coerceIn(0, (w - 8).coerceAtLeast(0))
        val outW = w - skip
        val bytesPerRow = (outW + 7) / 8
        out.esc("*r${outW}S")
        out.esc("*r1A")
        out.esc("*b2M")
        val px = IntArray(w)
        val line = ByteArray(bytesPerRow)
        val packed = ByteArray(bytesPerRow + bytesPerRow / 128 + 2)
        val bayer = intArrayOf(0, 8, 2, 10, 12, 4, 14, 6, 3, 11, 1, 9, 15, 7, 13, 5)
        for (y in 0 until src.height) {
            src.readRow(y, px)
            java.util.Arrays.fill(line, 0)
            val brow = (y and 3) * 4
            for (x in 0 until outW) {
                val p = px[x + skip]
                val lum = (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
                if (lum < bayer[brow + (x and 3)] * 16 + 8) line[x shr 3] = (line[x shr 3].toInt() or (0x80 shr (x and 7))).toByte()
            }
            var used = bytesPerRow
            while (used > 0 && line[used - 1].toInt() == 0) used--
            val n = packBits(line, used, packed)
            out.esc("*b${n}W")
            if (n > 0) out.write(packed, 0, n)
        }
        out.esc("*rB")
        out.write(0x0C) // form feed
    }

    /**
     * TIFF PackBits (PCL compression mode 2) of the first [len] bytes of [src] into [dst]; returns the encoded
     * length. 0..127 = copy the next n+1 bytes; -1..-127 = repeat the next byte 1-n times.
     */
    fun packBits(src: ByteArray, len: Int, dst: ByteArray): Int {
        var i = 0
        var o = 0
        while (i < len) {
            var run = 1
            while (i + run < len && run < 128 && src[i + run] == src[i]) run++
            if (run >= 2) {
                dst[o++] = (1 - run).toByte()
                dst[o++] = src[i]
                i += run
            } else {
                val start = i
                var lit = 0
                while (i < len && lit < 128) {
                    if (i + 1 < len && src[i + 1] == src[i]) break
                    i++; lit++
                }
                if (lit == 0) { i++; lit = 1 } // not reached: a repeat starts a run above
                dst[o++] = (lit - 1).toByte()
                System.arraycopy(src, start, dst, o, lit)
                o += lit
            }
        }
        return o
    }

    /** Decodes PackBits (tests). */
    fun unpackBits(src: ByteArray, len: Int, outLen: Int): ByteArray {
        val out = ByteArray(outLen)
        var i = 0; var o = 0
        while (i < len) {
            val n = src[i++].toInt()
            if (n >= 0) { System.arraycopy(src, i, out, o, n + 1); i += n + 1; o += n + 1 }
            else if (n != -128) { val c = 1 - n; java.util.Arrays.fill(out, o, o + c, src[i++]); o += c }
        }
        return out
    }

    fun end(out: OutputStream) {
        out.esc("E")
    }

    fun parseCmd(deviceId: String?): Set<String> {
        if (deviceId == null) return emptySet()
        val m = Regex("(?:CMD|COMMAND SET|CLS_CMD):([^;]*)", RegexOption.IGNORE_CASE).find(deviceId) ?: return emptySet()
        return m.groupValues[1].split(',').map { it.trim().uppercase() }.filter { it.isNotEmpty() }.toSet()
    }
}

/** Minimal PostScript level 2 image output for PostScript printers. */
object PostScriptEncoder {
    fun start(out: OutputStream, title: String) {
        out.write("%!PS-Adobe-3.0\n%%Title: ${title.replace('\n', ' ').take(60)}\n%%Pages: (atend)\n%%EndComments\n".toByteArray())
    }

    fun writePage(
        out: OutputStream, bmp: Bitmap, widthPt: Int, heightPt: Int, grayscale: Boolean, copies: Int, duplex: Int,
        setup: Boolean = true
    ) {
        val w = bmp.width
        val h = bmp.height
        val comps = if (grayscale) 1 else 3
        val dup = when (duplex) { 1 -> "/Duplex true /Tumble false"; 2 -> "/Duplex true /Tumble true"; else -> "/Duplex false" }
        if (setup) out.write("<< /PageSize [$widthPt $heightPt] /NumCopies $copies $dup >> setpagedevice\n".toByteArray())
        out.write("gsave $widthPt $heightPt scale\n".toByteArray())
        out.write("/DeviceRGB setcolorspace\n".toByteArray().takeIf { !grayscale } ?: "/DeviceGray setcolorspace\n".toByteArray())
        out.write(
            ("<< /ImageType 1 /Width $w /Height $h /BitsPerComponent 8 /Decode ${if (grayscale) "[0 1]" else "[0 1 0 1 0 1]"} " +
                "/ImageMatrix [$w 0 0 -$h 0 $h] /DataSource currentfile /ASCIIHexDecode filter >> image\n").toByteArray()
        )
        val hex = "0123456789ABCDEF".toByteArray()
        val px = IntArray(w)
        val buf = ByteArrayOutputStream()
        var col = 0
        for (y in 0 until h) {
            bmp.getPixels(px, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val p = px[x]
                val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
                if (grayscale) {
                    val l = (r * 299 + g * 587 + b * 114) / 1000
                    buf.write(hex[l shr 4].toInt()); buf.write(hex[l and 15].toInt())
                } else {
                    buf.write(hex[r shr 4].toInt()); buf.write(hex[r and 15].toInt())
                    buf.write(hex[g shr 4].toInt()); buf.write(hex[g and 15].toInt())
                    buf.write(hex[b shr 4].toInt()); buf.write(hex[b and 15].toInt())
                }
                col += comps * 2
                if (col >= 72) { buf.write('\n'.code); col = 0 }
            }
            if (buf.size() > 64 * 1024) { buf.writeTo(out); buf.reset() }
        }
        buf.write(">\n".toByteArray())
        buf.writeTo(out)
        out.write("grestore showpage\n".toByteArray())
    }

    fun end(out: OutputStream) { out.write("%%Trailer\n%%EOF\n".toByteArray()) }
}
