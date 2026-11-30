package com.printgo.app

import com.printgo.app.data.print.BlankRowSource
import com.printgo.app.data.print.ChunkPipe
import com.printgo.app.data.print.PclEncoder
import com.printgo.app.data.print.RowSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.random.Random

/** Faster large jobs: compressed PCL rows and pages streamed to the printer while they are being made. */
class PrintSpeedTest {

    @Test
    fun packBitsRoundTrip() {
        val rnd = Random(5)
        val cases = listOf(
            ByteArray(310), // all white
            ByteArray(310) { 0xFF.toByte() },
            ByteArray(310) { rnd.nextInt(256).toByte() }, // noise: literal blocks
            ByteArray(310) { if (it % 40 < 20) 0 else 0x5A }, // runs and changes
            byteArrayOf(1, 2, 2, 3, 3, 3, 4),
            byteArrayOf(7)
        )
        for (src in cases) {
            val dst = ByteArray(src.size + src.size / 128 + 2)
            val n = PclEncoder.packBits(src, src.size, dst)
            assertTrue("encoded fits", n <= dst.size)
            assertArrayEquals(src, PclEncoder.unpackBits(dst, n, src.size))
        }
    }

    @Test
    fun blankPclPageIsTinyAndTextPageMuchSmallerThanUncompressed() {
        val w = 2480; val h = 3508
        val blank = ByteArrayOutputStream()
        PclEncoder.writePage(blank, BlankRowSource(w, h), 300, 71)
        // Each white row is only its row command ("ESC*b0W"); uncompressed it was ~300 bytes per row.
        assertTrue("blank page ${blank.size()} bytes", blank.size() < h * 8)

        // A "text" page: dark strokes on a few lines
        val text = object : RowSource {
            override val width = w
            override val height = h
            override fun readRow(y: Int, out: IntArray) {
                java.util.Arrays.fill(out, 0, w, -1)
                if (y % 60 in 10..24) for (x in 300 until 2200) if ((x / 7) % 3 != 0) out[x] = 0xFF000000.toInt()
            }
        }
        val page = ByteArrayOutputStream()
        PclEncoder.writePage(page, text, 300, 71)
        val uncompressed = h.toLong() * ((w - 71 + 7) / 8)
        assertTrue("text page ${page.size()} vs $uncompressed", page.size() < uncompressed / 3)
        val s = String(page.toByteArray(), Charsets.ISO_8859_1)
        assertTrue(s.contains("\u001B*b2M"))
    }

    @Test
    fun pipePassesEverythingInOrder() {
        val pipe = ChunkPipe(capacityChunks = 2, chunkSize = 1000)
        val data = ByteArray(250_000) { (it * 31).toByte() }
        val writer = Thread {
            pipe.output.use { o ->
                var i = 0
                while (i < data.size) { val n = minOf(777, data.size - i); o.write(data, i, n); i += n; if (i % 7770 == 0) o.flush() }
            }
        }
        writer.start()
        val got = pipe.input.readBytes()
        writer.join()
        assertArrayEquals(data, got)
        assertEquals(data.size.toLong(), pipe.bytesWritten)
    }

    @Test
    fun rendererErrorReachesTheSender() {
        val pipe = ChunkPipe(capacityChunks = 2, chunkSize = 100)
        Thread {
            pipe.output.write(ByteArray(150))
            pipe.fail(IllegalStateException("bad page"))
        }.start()
        try {
            pipe.input.readBytes()
            fail("expected an error")
        } catch (e: IOException) {
            assertEquals("bad page", e.message)
        }
    }

    @Test
    fun cancelledSenderStopsTheRenderer() {
        val pipe = ChunkPipe(capacityChunks = 1, chunkSize = 10)
        var error: Throwable? = null
        val writer = Thread {
            try { repeat(1000) { pipe.output.write(ByteArray(10)) } } catch (e: IOException) { error = e }
        }
        writer.start()
        Thread.sleep(100)
        pipe.cancel()
        writer.join(3000)
        assertTrue("renderer stopped", !writer.isAlive && error != null)
    }
}
