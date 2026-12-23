package cc.iwakura.total3.posil

import java.io.ByteArrayOutputStream
import java.io.IOException

/** Writer for the subset of `android.os.Parcel` encoding POSIL uses (32-bit little-endian). */
class ParcelOut {
    private val out = ByteArrayOutputStream()

    fun int(value: Int) = apply {
        out.write(value and 0xff)
        out.write((value shr 8) and 0xff)
        out.write((value shr 16) and 0xff)
        out.write((value shr 24) and 0xff)
    }

    /** Count followed by the values, the "ints" argument kind. */
    fun ints(vararg values: Int) = apply {
        int(values.size)
        values.forEach { int(it) }
    }

    /** Length, bytes, zero padding to a multiple of four; `null` is length -1. */
    fun bytes(value: ByteArray?) = apply {
        if (value == null) {
            int(-1)
        } else {
            int(value.size)
            out.write(value)
            repeat((4 - value.size % 4) % 4) { out.write(0) }
        }
    }

    /** Android `Parcel.writeString`: int32 length, UTF-16LE chars, NUL, padded to a multiple of four. */
    fun str(value: String) = apply {
        int(value.length)
        val raw = value.toByteArray(Charsets.UTF_16LE)
        out.write(raw)
        out.write(0); out.write(0)
        repeat((4 - (raw.size + 2) % 4) % 4) { out.write(0) }
    }

    fun toByteArray(): ByteArray = out.toByteArray()
}

/** Reader for the same encoding. Throws [IOException] on underflow. */
class ParcelIn(private val data: ByteArray) {
    private var pos = 0

    val available get() = data.size - pos

    fun int(): Int {
        if (available < 4) throw IOException("parcel underflow at $pos")
        val v = (data[pos].toInt() and 0xff) or ((data[pos + 1].toInt() and 0xff) shl 8) or
            ((data[pos + 2].toInt() and 0xff) shl 16) or ((data[pos + 3].toInt() and 0xff) shl 24)
        pos += 4
        return v
    }

    fun bytes(): ByteArray? {
        val length = int()
        if (length < 0) return null
        if (length > available) throw IOException("parcel underflow: byte array of $length, $available left")
        val value = data.copyOfRange(pos, pos + length)
        pos += minOf((length + 3) and 3.inv(), available)
        return value
    }
}
