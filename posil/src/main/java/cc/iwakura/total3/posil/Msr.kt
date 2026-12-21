package cc.iwakura.total3.posil

/**
 * The magnetic stripe reader. Sequence and data format from the firmware guide (MSR.md).
 *
 * Track data is cardholder data. Nothing here turns it into a `String`, logs it or keeps it:
 * [read] returns a [Summary] with the truncated number only, and zeroes every array that held
 * a track before it returns. Code built on this module must not store or transmit a swipe.
 */
object Msr {
    const val CODE_NO_SWIPE = 0xFD43

    /**
     * What may be shown of a swipe. It never holds the name, the expiry date, the service code
     * or the discretionary data; only whether the name and expiry were present.
     */
    class Summary(
        /** First six and last four digits with the rest as `•`, grouped in fours; under 13 digits only the last four. `null` when no number could be parsed. */
        val maskedNumber: String?,
        /** The first digit of the number, enough to name the card network; 0 when unknown. */
        val leadingDigits: Int,
        val digitCount: Int,
        val luhnValid: Boolean,
        /** Length in bytes of tracks 1, 2 and 3 as received (0 = absent). Safe to log. */
        val trackLengths: IntArray,
        val nameHidden: Boolean,
        val expiryHidden: Boolean,
    ) {
        /** Lengths only, for logs: `T1=76 T2=33 T3=0`. */
        fun lengthsOnly() = "T1=${trackLengths[0]} T2=${trackLengths[1]} T3=${trackLengths[2]}"
    }

    /** Start and end (exclusive) of each track's value inside the TLV list; `null` when malformed. */
    private fun tracks(data: ByteArray): Array<IntRange?>? {
        val found = arrayOfNulls<IntRange>(3)
        var at = 0
        while (at < data.size) {
            if (at + 2 > data.size) return null
            val tag = data[at].toInt() and 0xff
            var length = data[at + 1].toInt() and 0xff
            at += 2
            if (length == 0x81 || length == 0x82) {
                val count = length and 3
                if (at + count > data.size) return null
                length = 0
                repeat(count) { length = (length shl 8) or (data[at++].toInt() and 0xff) }
            } else if (length >= 0x80) {
                return null
            }
            if (at + length > data.size) return null
            if (tag in 1..3 && length > 0) found[tag - 1] = at until at + length
            at += length
        }
        return found
    }

    /**
     * Whether [data] is a swipe: a well-formed list with at least one non-empty track made of
     * printable characters. Filters the two replies the reader gives without a swipe (three
     * empty tracks, and a short status echo after opening).
     */
    fun hasTrackData(data: ByteArray): Boolean {
        val found = tracks(data) ?: return false
        if (found.all { it == null }) return false
        return found.filterNotNull().all { range -> range.all { data[it] in 0x20..0x7E } }
    }

    /** Summarizes a swipe and zeroes [data]. */
    fun summarize(data: ByteArray): Summary {
        try {
            val found = tracks(data) ?: arrayOfNulls(3)
            val lengths = IntArray(3) { found[it]?.count() ?: 0 }
            // Track 2: [;] PAN = YYMM ...   Track 1: [%] B PAN ^ NAME ^ YYMM ...
            var digits: IntRange? = null
            var expiry = false
            var name = false
            found[1]?.let { track ->
                val start = if (data[track.first] == ';'.code.toByte()) track.first + 1 else track.first
                val end = (start..track.last).firstOrNull { data[it] == '='.code.toByte() }
                if (end != null && end > start) {
                    digits = start until end
                    expiry = track.last - end >= 4
                }
            }
            found[0]?.let { track ->
                var start = if (data[track.first] == '%'.code.toByte()) track.first + 1 else track.first
                if (start <= track.last && data[start] !in '0'.code..'9'.code) start++ // the format code
                val first = (start..track.last).firstOrNull { data[it] == '^'.code.toByte() }
                val second = first?.let { f -> (f + 1..track.last).firstOrNull { data[it] == '^'.code.toByte() } }
                if (first != null && first > start && digits == null) digits = start until first
                if (first != null && second != null) {
                    name = second - first > 1
                    expiry = expiry || track.last - second >= 4
                }
            }
            val number = digits?.takeIf { range -> range.all { data[it] in '0'.code..'9'.code } }
            if (number == null) return Summary(null, 0, 0, false, lengths, name, expiry)
            val count = number.count()
            var sum = 0
            for ((fromRight, index) in number.reversed().withIndex()) {
                val digit = data[index] - '0'.code
                sum += if (fromRight % 2 == 1) (digit * 2).let { if (it > 9) it - 9 else it } else digit
            }
            val masked = CharArray(count) { at ->
                val visible = if (count >= 13) at < 6 || at >= count - 4 else at >= count - 4
                if (visible) (data[number.first + at].toInt()).toChar() else '•'
            }
            val grouped = masked.toList().chunked(4).joinToString(" ") { it.joinToString("") }
            return Summary(grouped, data[number.first] - '0'.code, count, sum % 10 == 0, lengths, name, expiry)
        } finally {
            data.fill(0)
        }
    }

    /**
     * Opens the reader, waits up to [waitMs] for a swipe and returns its summary. The reader is
     * closed whatever happens. Blocking; never call it on the main thread.
     *
     * @throws ReaderException when the reader does not open, nothing is swiped, or it is cancelled
     */
    fun read(
        client: PosilClient,
        waitMs: Long = 30_000,
        pollMs: Long = 2_000,
        cancelled: () -> Boolean = { false },
    ): Summary = client.session {
        val opened = client.request(Posil.MAGCARD_OPEN)
        if (opened.error != 0) {
            throw ReaderException(ReaderException.Problem.OPEN_FAILED, "MAGCARD_OPEN error ${opened.error}")
        }
        client.collectSwipes = true
        try {
            val deadline = System.nanoTime() + waitMs * 1_000_000
            var nextPoll = 0L
            while (true) {
                if (cancelled()) throw ReaderException(ReaderException.Problem.CANCELLED, "cancelled")
                var candidate: ByteArray? = null
                if (System.nanoTime() >= nextPoll) {
                    nextPoll = System.nanoTime() + pollMs * 1_000_000
                    val reply = client.request(Posil.MAGCARD_GET_DATA)
                    candidate = reply.body.data?.also { if (!reply.ok) it.fill(0) }?.takeIf { reply.ok }
                }
                if (candidate == null) {
                    candidate = try {
                        client.swipes.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw ReaderException(ReaderException.Problem.CANCELLED, "interrupted")
                    }
                }
                if (candidate != null) {
                    if (hasTrackData(candidate)) return@session summarize(candidate)
                    candidate.fill(0) // not a swipe: wipe it anyway
                }
                if (System.nanoTime() >= deadline) {
                    throw ReaderException(ReaderException.Problem.NO_CARD, "no swipe in $waitMs ms")
                }
            }
            @Suppress("UNREACHABLE_CODE") throw IllegalStateException()
        } finally {
            client.collectSwipes = false
            runCatching { client.request(Posil.MAGCARD_CLOSE, timeoutMs = 3_000) }
            // A swipe that arrived after the one taken, or after the timeout, is wiped unseen.
            while (true) (client.swipes.poll() ?: break).fill(0)
        }
    }
}
