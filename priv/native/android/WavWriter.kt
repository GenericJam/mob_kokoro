// mob_kokoro plugin: 16-bit mono PCM WAV writer. The header's sizes are
// patched on close, so samples stream to disk as each sentence is generated.
package io.mob.kokoro

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WavWriter(file: File, private val sampleRate: Int) : Closeable {
    private val raf = RandomAccessFile(file, "rw")
    private var dataBytes = 0L
    private var buf = ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN)

    init {
        raf.setLength(0)
        raf.write(header(0))
    }

    /** Frames written so far. */
    val frames: Long get() = dataBytes / 2

    fun write(samples: FloatArray) {
        val bytes = samples.size * 2
        if (buf.capacity() < bytes) buf = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.clear()
        for (s in samples) {
            val c = if (s > 1f) 1f else if (s < -1f) -1f else s
            buf.putShort((c * 32767f).toInt().toShort())
        }
        raf.write(buf.array(), 0, bytes)
        dataBytes += bytes
    }

    fun silence(frames: Int) {
        if (frames <= 0) return
        val zeros = ByteArray(frames * 2)
        raf.write(zeros)
        dataBytes += zeros.size
    }

    override fun close() {
        raf.seek(0)
        raf.write(header(dataBytes))
        raf.close()
    }

    private fun header(data: Long): ByteArray {
        val b = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt((36 + data).toInt()).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
        b.putInt(sampleRate).putInt(sampleRate * 2).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(data.toInt())
        return b.array()
    }
}
