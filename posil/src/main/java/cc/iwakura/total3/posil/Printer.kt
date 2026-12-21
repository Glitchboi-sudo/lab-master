package cc.iwakura.total3.posil

import java.util.concurrent.TimeUnit

/**
 * The thermal printer: 384 dots per line, one bit per dot, most significant bit leftmost, 1 = black.
 * It has no fonts; a job is an image sent in chunks. From the developer guide's PRINTER.md.
 */
object Printer {
    const val WIDTH = 384
    const val BYTES_PER_LINE = WIDTH / 8
    const val MAX_LINES_PER_CHUNK = 20
    const val FEED_AFTER_JOB = 96

    const val CODE_NO_PAPER = 0xFDA7
    const val CODE_OVERHEAT = 0xFDA6
    const val MAX_TEMPERATURE = 70

    class PrintException(val problem: Problem, message: String) : Exception(message)

    enum class Problem { NO_PRINTER, NO_PAPER, TOO_HOT, STATUS_UNKNOWN, REFUSED, FAILED }

    data class Status(val type: Int, val width: Int, val name: String?, val temperature: Int?, val paper: Boolean?)

    /** The data of a PRINTER_CHECK reply: type, BE16 width, BE16 height, then TLVs 01 name, 02 °C, 03 paper. */
    fun decodeStatus(data: ByteArray): Status? {
        if (data.size < 5) return null
        var name: String? = null
        var temperature: Int? = null
        var paper: Boolean? = null
        var at = 5
        while (at + 2 <= data.size) {
            val tag = data[at].toInt() and 0xff
            val length = data[at + 1].toInt() and 0xff
            if (length >= 0x80 || at + 2 + length > data.size) break
            val value = data.copyOfRange(at + 2, at + 2 + length)
            when (tag) {
                1 -> name = String(value, Charsets.US_ASCII)
                2 -> if (length == 1) temperature = value[0].toInt() // signed
                3 -> if (length == 1) paper = value[0].toInt() == 1
            }
            at += 2 + length
        }
        return Status(
            type = data[0].toInt() and 0xff,
            width = ((data[1].toInt() and 0xff) shl 8) or (data[2].toInt() and 0xff),
            name = name, temperature = temperature, paper = paper,
        )
    }

    /**
     * Packs ARGB pixels (row-major, [width] at most 384) into 48-byte lines. A pixel is black when
     * it is mostly opaque and dark. Narrower images are centred.
     */
    fun pack(pixels: IntArray, width: Int, height: Int): ByteArray {
        require(width in 1..WIDTH && pixels.size == width * height) { "image must be 1..$WIDTH px wide" }
        val raster = ByteArray(height * BYTES_PER_LINE)
        val left = (WIDTH - width) / 2
        for (y in 0 until height) {
            for (x in 0 until width) {
                val p = pixels[y * width + x]
                val alpha = p ushr 24
                val luminance = (((p shr 16) and 0xff) * 299 + ((p shr 8) and 0xff) * 587 + (p and 0xff) * 114) / 1000
                if (alpha >= 128 && luminance <= 127) {
                    val dot = left + x
                    val index = y * BYTES_PER_LINE + dot / 8
                    raster[index] = (raster[index].toInt() or (0x80 shr (dot % 8))).toByte()
                }
            }
        }
        return raster
    }

    /** Splits a raster into chunks of at most 20 lines (`[0x80 | n]` + n × 48 bytes) and appends a blank feed. */
    fun chunks(raster: ByteArray, feed: Int = FEED_AFTER_JOB): List<ByteArray> {
        require(raster.isNotEmpty() && raster.size % BYTES_PER_LINE == 0) { "raster must be whole 48-byte lines" }
        val out = mutableListOf<ByteArray>()
        var line = 0
        val lines = raster.size / BYTES_PER_LINE
        while (line < lines) {
            val n = minOf(MAX_LINES_PER_CHUNK, lines - line)
            out += byteArrayOf((0x80 or n).toByte()) + raster.copyOfRange(line * BYTES_PER_LINE, (line + n) * BYTES_PER_LINE)
            line += n
        }
        var left = feed
        while (left > 0) {
            val n = minOf(127, left)
            out += byteArrayOf(n.toByte())
            left -= n
        }
        return out
    }

    /** Asks the printer how it is and refuses to continue unless there is paper and it is below 70 °C. */
    fun check(client: PosilClient): Status {
        val reply = client.request(Posil.PRINTER_CHECK, ParcelOut().bytes(null).toByteArray(), 5_000)
        val status = reply.body.data?.takeIf { reply.ok }?.let(::decodeStatus)
            ?: throw PrintException(Problem.STATUS_UNKNOWN, "printer status unavailable (error ${reply.error}, code ${reply.body.code})")
        if (status.type == 0) throw PrintException(Problem.NO_PRINTER, "no printer")
        if (status.paper != true) throw PrintException(Problem.NO_PAPER, "no paper")
        val temperature = status.temperature ?: throw PrintException(Problem.STATUS_UNKNOWN, "no temperature reading")
        if (temperature >= MAX_TEMPERATURE) throw PrintException(Problem.TOO_HOT, "print head at $temperature °C")
        return status
    }

    /**
     * Prints a raster produced by [pack]: status gate, the factory density and speed, the chunks
     * one at a time, then waits for the printer to report them done. Blocking.
     */
    fun print(client: PosilClient, raster: ByteArray): Status = client.session {
        val status = check(client)
        // Factory defaults, the only values verified on the device: gray 1200, heat 64, step 400.
        for (tlv in listOf(byteArrayOf(0x41, 2, 0x04, 0xB0.toByte()), byteArrayOf(0x42, 1, 0x40), byteArrayOf(0x43, 2, 0x01, 0x90.toByte()))) {
            val reply = client.request(Posil.PRINTER_SET_PARAM, ParcelOut().bytes(tlv).toByteArray(), 5_000)
            if (!reply.ok) throw PrintException(Problem.FAILED, "printer parameter refused (error ${reply.error}, code ${reply.body.code})")
        }
        client.printResults.clear()
        val job = chunks(raster)
        var done = 0
        fun absorb(code: Int) {
            when (code) {
                0 -> done++
                CODE_NO_PAPER -> throw PrintException(Problem.NO_PAPER, "paper ran out")
                CODE_OVERHEAT -> throw PrintException(Problem.TOO_HOT, "print head overheated")
                else -> throw PrintException(Problem.FAILED, "printer reported code 0x${Integer.toHexString(code)}")
            }
        }
        for ((index, chunk) in job.withIndex()) {
            val args = ParcelOut().int(job.size).int(index).bytes(chunk).toByteArray()
            val reply = client.request(Posil.PRINTER_PRINT, args, 10_000)
            when (reply.error) {
                0 -> {}
                Posil.ERROR_NOT_SUPPORTED -> throw PrintException(Problem.REFUSED, "the daemon reports no printer")
                else -> throw PrintException(Problem.FAILED, "chunk $index refused (error ${reply.error})")
            }
            while (true) absorb(client.printResults.poll() ?: break)
        }
        // Done when at least total - 1 chunks were reported good (the manufacturer's rule).
        val deadline = System.nanoTime() + (15_000L + 500L * job.size) * 1_000_000
        while (done < job.size - 1) {
            val left = deadline - System.nanoTime()
            val code = if (left > 0) client.printResults.poll(left, TimeUnit.NANOSECONDS) else null
            absorb(code ?: throw PrintException(Problem.FAILED, "the printer did not confirm the job ($done of ${job.size} chunks)"))
        }
        status
    }
}
