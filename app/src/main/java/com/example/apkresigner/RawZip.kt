package com.example.apkresigner

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * Минимальный ZIP-копировщик для APK: неизменённые записи переносятся как есть
 * (сжатые байты копируются без распаковки/пережатия), а заново сжимаются только
 * изменённые файлы. На больших APK это в разы быстрее, чем ZipOutputStream.
 * zip64 не поддерживается (readCentralDirectory вернёт null — тогда патч пропускается).
 */
object RawZip {

    class Entry(
        val name: String,
        val method: Int,
        val time: Int,
        val date: Int,
        val crc: Int,
        val compressedSize: Long,
        val size: Long,
        val localHeaderOffset: Long,
    )

    private const val SIG_LOCAL = 0x04034b50
    private const val SIG_CENTRAL = 0x02014b50
    private const val SIG_EOCD = 0x06054b50
    private const val FLAG_UTF8 = 0x0800
    private const val STORED = 0
    private const val DEFLATED = 8

    fun readCentralDirectory(file: File): List<Entry>? = RandomAccessFile(file, "r").use { raf ->
        val len = raf.length()
        val tailLen = minOf(len, 65_557L).toInt()
        val tail = ByteArray(tailLen)
        raf.seek(len - tailLen); raf.readFully(tail)
        val t = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)

        var eocd = -1
        for (i in tailLen - 22 downTo 0) if (t.getInt(i) == SIG_EOCD) { eocd = i; break }
        if (eocd < 0) return null

        val count = t.getShort(eocd + 10).toInt() and 0xFFFF
        val cdSize = t.getInt(eocd + 12).toLong() and 0xFFFFFFFFL
        val cdOffset = t.getInt(eocd + 16).toLong() and 0xFFFFFFFFL
        if (count == 0xFFFF || cdOffset == 0xFFFFFFFFL || cdSize > Int.MAX_VALUE) return null

        val cd = ByteArray(cdSize.toInt())
        raf.seek(cdOffset); raf.readFully(cd)
        val c = ByteBuffer.wrap(cd).order(ByteOrder.LITTLE_ENDIAN)

        val out = ArrayList<Entry>(count)
        var p = 0
        repeat(count) {
            if (p + 46 > cd.size || c.getInt(p) != SIG_CENTRAL) return null
            val nameLen = c.getShort(p + 28).toInt() and 0xFFFF
            val extraLen = c.getShort(p + 30).toInt() and 0xFFFF
            val commentLen = c.getShort(p + 32).toInt() and 0xFFFF
            val localOff = c.getInt(p + 42).toLong() and 0xFFFFFFFFL
            if (localOff == 0xFFFFFFFFL) return null
            out += Entry(
                name = String(cd, p + 46, nameLen, Charsets.UTF_8),
                method = c.getShort(p + 10).toInt() and 0xFFFF,
                time = c.getShort(p + 12).toInt() and 0xFFFF,
                date = c.getShort(p + 14).toInt() and 0xFFFF,
                crc = c.getInt(p + 16),
                compressedSize = c.getInt(p + 20).toLong() and 0xFFFFFFFFL,
                size = c.getInt(p + 24).toLong() and 0xFFFFFFFFL,
                localHeaderOffset = localOff,
            )
            p += 46 + nameLen + extraLen + commentLen
        }
        out
    }

    class Writer(input: File, output: File) : Closeable {
        private val raf = RandomAccessFile(input, "r")
        private val out = CountingStream(BufferedOutputStream(FileOutputStream(output), 1 shl 16))
        private val central = ByteArrayOutputStream()
        private var count = 0
        private val buf = ByteArray(1 shl 16)

        /** Копирует запись [e] под именем [name] без распаковки. */
        fun addRaw(e: Entry, name: String) {
            val dataOffset = dataOffsetOf(e)
            writeHeaders(name, e.method, e.time, e.date, e.crc, e.compressedSize, e.size)
            raf.seek(dataOffset)
            var left = e.compressedSize
            while (left > 0) {
                val n = raf.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                if (n < 0) error("Обрезанный APK: ${e.name}")
                out.write(buf, 0, n); left -= n
            }
        }

        /** Записывает новое содержимое [data] (сжимается тем же методом, что был у [e]). */
        fun addData(e: Entry, name: String, data: ByteArray) {
            val crc = CRC32().apply { update(data) }.value.toInt()
            if (e.method == STORED) {
                writeHeaders(name, STORED, e.time, e.date, crc, data.size.toLong(), data.size.toLong())
                out.write(data)
            } else {
                val packed = deflate(data)
                writeHeaders(name, DEFLATED, e.time, e.date, crc, packed.size.toLong(), data.size.toLong())
                out.write(packed)
            }
        }

        private fun dataOffsetOf(e: Entry): Long {
            val h = ByteArray(30)
            raf.seek(e.localHeaderOffset); raf.readFully(h)
            val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
            if (b.getInt(0) != SIG_LOCAL) error("Битый локальный заголовок: ${e.name}")
            val nameLen = b.getShort(26).toInt() and 0xFFFF
            val extraLen = b.getShort(28).toInt() and 0xFFFF
            return e.localHeaderOffset + 30 + nameLen + extraLen
        }

        private fun writeHeaders(
            name: String, method: Int, time: Int, date: Int, crc: Int, csize: Long, size: Long
        ) {
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            val offset = out.count
            if (offset > 0xFFFFFFFFL) error("APK больше 4 ГБ не поддерживается")

            val lh = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
            lh.putInt(SIG_LOCAL).putShort(20).putShort(FLAG_UTF8.toShort()).putShort(method.toShort())
                .putShort(time.toShort()).putShort(date.toShort()).putInt(crc)
                .putInt(csize.toInt()).putInt(size.toInt())
                .putShort(nameBytes.size.toShort()).putShort(0)
            out.write(lh.array()); out.write(nameBytes)

            val ch = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN)
            ch.putInt(SIG_CENTRAL).putShort(20).putShort(20).putShort(FLAG_UTF8.toShort())
                .putShort(method.toShort()).putShort(time.toShort()).putShort(date.toShort())
                .putInt(crc).putInt(csize.toInt()).putInt(size.toInt())
                .putShort(nameBytes.size.toShort()).putShort(0).putShort(0)
                .putShort(0).putShort(0).putInt(0).putInt(offset.toInt())
            central.write(ch.array()); central.write(nameBytes)
            count++
        }

        private fun deflate(data: ByteArray): ByteArray {
            val d = Deflater(Deflater.DEFAULT_COMPRESSION, true)
            try {
                d.setInput(data); d.finish()
                val res = ByteArrayOutputStream(maxOf(64, data.size / 2))
                while (!d.finished()) {
                    val n = d.deflate(buf)
                    res.write(buf, 0, n)
                }
                return res.toByteArray()
            } finally {
                d.end()
            }
        }

        override fun close() {
            try {
                val cdOffset = out.count
                val cd = central.toByteArray()
                out.write(cd)
                val eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
                eocd.putInt(SIG_EOCD).putShort(0).putShort(0)
                    .putShort(count.toShort()).putShort(count.toShort())
                    .putInt(cd.size).putInt(cdOffset.toInt()).putShort(0)
                out.write(eocd.array())
                out.flush()
            } finally {
                out.close(); raf.close()
            }
        }
    }

    private class CountingStream(private val target: OutputStream) : OutputStream() {
        var count = 0L; private set
        override fun write(b: Int) { target.write(b); count++ }
        override fun write(b: ByteArray, off: Int, len: Int) { target.write(b, off, len); count += len }
        override fun flush() = target.flush()
        override fun close() = target.close()
    }
}
