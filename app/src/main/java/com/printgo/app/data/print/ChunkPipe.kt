package com.printgo.app.data.print

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Hands printer data from the page renderer (one thread) to the connection (another thread) while it is being
 * made, so the printer starts on page 1 while later pages are still being prepared. At most
 * [capacityChunks] × [chunkSize] bytes wait in between, so memory stays small however long the job is.
 *
 * The renderer writes to [output] and closes it at the end (or calls [fail]); the sender reads [input] until -1.
 * If the sender gives up, it calls [cancel] and the renderer's next write throws, so it stops too.
 */
class ChunkPipe(private val capacityChunks: Int = 32, private val chunkSize: Int = 64 * 1024) {

    private object End
    private class Failed(val error: Throwable)

    private val queue = ArrayBlockingQueue<Any>(capacityChunks)

    @Volatile
    private var cancelled = false

    /** Bytes handed over so far (for progress). */
    @Volatile
    var bytesWritten = 0L
        private set

    private fun put(item: Any) {
        while (!queue.offer(item, 200, TimeUnit.MILLISECONDS)) {
            if (cancelled) throw IOException("The printer connection was closed.")
        }
        if (cancelled) throw IOException("The printer connection was closed.")
    }

    /** Stops the renderer (the sender failed or the job was cancelled). */
    fun cancel() {
        cancelled = true
        queue.clear()
    }

    /** Passes a renderer error to the reading side. */
    fun fail(error: Throwable) {
        if (cancelled) return
        try { put(Failed(error)) } catch (_: IOException) { }
    }

    val output: OutputStream = object : OutputStream() {
        private var buf = ByteArray(chunkSize)
        private var pos = 0
        private var closed = false

        private fun push() {
            if (pos == 0) return
            put(buf.copyOf(pos))
            bytesWritten += pos
            pos = 0
        }

        override fun write(b: Int) {
            if (pos == buf.size) push()
            buf[pos++] = b.toByte()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var o = off
            var left = len
            while (left > 0) {
                if (pos == buf.size) push()
                val n = minOf(left, buf.size - pos)
                System.arraycopy(b, o, buf, pos, n)
                pos += n; o += n; left -= n
            }
        }

        /** Sends what is waiting so far (end of a page), so the printer is never starved for long. */
        override fun flush() = push()

        override fun close() {
            if (closed) return
            closed = true
            push()
            put(End)
        }
    }

    val input: InputStream = object : InputStream() {
        private var cur: ByteArray? = null
        private var pos = 0
        private var ended = false

        /** Next chunk, or false at the end. */
        private fun next(): Boolean {
            if (ended) return false
            while (true) {
                if (cancelled) throw IOException("Cancelled.")
                when (val item = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue) {
                    End -> { ended = true; return false }
                    is Failed -> { ended = true; throw IOException(item.error.message ?: "Could not prepare the pages.", item.error) }
                    is ByteArray -> { cur = item; pos = 0; return true }
                }
            }
        }

        override fun read(): Int {
            while (cur == null || pos >= cur!!.size) if (!next()) return -1
            return cur!![pos++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (cur == null || pos >= cur!!.size) if (!next()) return -1
            val c = cur!!
            val n = minOf(len, c.size - pos)
            System.arraycopy(c, pos, b, off, n)
            pos += n
            return n
        }
    }
}
