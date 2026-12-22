package cc.iwakura.total3.posil

import java.io.IOException

/** Why a card read did not start. */
class ReaderException(val problem: Problem, message: String) : IOException(message) {
    enum class Problem {
        /** Nothing was presented before the wait ran out. */
        NO_CARD,
        /** More than one contactless card is in the field. */
        SEVERAL_CARDS,
        /** The reader refused to open or to power the card. */
        OPEN_FAILED,
        /** The reader reported a card in a layout this module cannot parse. */
        UNREADABLE,
        /** The caller cancelled the wait. */
        CANCELLED,
    }
}

/** Exchanges one command APDU. Returns the answer with its status word, or `null` when the card is silent. */
fun interface ApduChannel {
    fun exchange(command: ByteArray): ByteArray?
}

/** The gate every command APDU passes before it reaches a card. */
object Apdu {
    /**
     * `null` when the APDU may be sent, else why it is refused. Refused by instruction byte,
     * whatever the class: PIN handling (VERIFY, CHANGE and RESET of reference data) and the
     * commands that take part in a payment (INTERNAL AUTHENTICATE, GENERATE AC). Extend
     * deliberately; nothing here may ever send a PIN to a card.
     *
     * [allowPinVerify] is the single, narrow exception for the app's "chip + NIP" flow: a VERIFY
     * of an offline plaintext PIN (`00 20 00 80 08 <8-byte block>`). CHANGE/RESET, any other
     * P1/P2 and enciphered PIN formats stay refused, and the default is still refusal.
     */
    fun refusal(command: ByteArray, allowPinVerify: Boolean = false): String? {
        if (command.size < 4) return "APDU shorter than a header"
        val ins = command[1].toInt() and 0xff
        if (allowPinVerify && ins == 0x20) {
            val plainOffline = (command[0].toInt() and 0xff) == 0x00 &&
                (command[2].toInt() and 0xff) == 0x00 &&
                (command[3].toInt() and 0xff) == 0x80 &&
                command.size == 13 && (command[4].toInt() and 0xff) == 0x08
            return if (plainOffline) null
            else "only plaintext offline PIN VERIFY (00 20 00 80 08 <block>) is allowed"
        }
        return when (ins) {
            0x20, 0x24, 0x2C -> "PIN commands are never sent to a card"
            0x88, 0xAE -> "authentication and cryptogram commands are not sent"
            else -> null
        }
    }

    internal fun channel(client: PosilClient, cmd: Int, allowPinVerify: Boolean = false) = ApduChannel { command ->
        refusal(command, allowPinVerify)?.let { throw PosilException(PosilException.Reason.REFUSED, it) }
        val reply = client.request(cmd, ParcelOut().bytes(command).toByteArray(), 5_000)
        reply.body.data?.takeIf { reply.ok && it.size >= 2 }
    }

    /**
     * ISO 9564-1 format 2 block for an offline plaintext PIN: nibble `2` + digit count, the digits
     * packed in BCD, `F` filler to 8 bytes (4-digit 1234 -> `24 12 34 FF FF FF FF FF`).
     */
    fun pinBlockFormat2(pin: CharArray): ByteArray {
        require(pin.size in 4..12) { "PIN length must be 4..12 digits" }
        require(pin.all { it in '0'..'9' }) { "PIN must be digits only" }
        val block = ByteArray(8) { 0xFF.toByte() }
        block[0] = ((0x20 or pin.size) and 0xFF).toByte()
        var i = 0
        while (i < pin.size) {
            val hi = pin[i] - '0'
            val lo = if (i + 1 < pin.size) pin[i + 1] - '0' else 0x0F
            block[1 + i / 2] = ((hi shl 4) or lo).toByte()
            i += 2
        }
        return block
    }

    /** VERIFY for an offline plaintext PIN (P2 = 0x80). Pairs with [pinBlockFormat2]. */
    fun verifyPlain(pinBlock: ByteArray): ByteArray {
        require(pinBlock.size == 8) { "PIN block must be 8 bytes" }
        return byteArrayOf(0x00, 0x20, 0x00, 0x80.toByte(), 0x08) + pinBlock
    }
}

/** The contactless reader (ISO 14443 A/B, APDU level). Sequences from the firmware guide, PICC.md §3. */
object Picc {
    const val CODE_NO_CARD = 0xF319
    const val CODE_SEVERAL_CARDS = 0xF37C

    /** posrelay resets the touch/NFC coexistence node shortly after a close; the next open waits for it. */
    const val SETTLE_MS = 200L
    private const val REMOVE = 'R'.code

    /** What the reader reports about the card it selected. */
    class Target(
        /** `'A'` (0x41) or `'B'` (0x42) as the reader names the card type. */
        val type: Int,
        /** Logical channel, needed to release the card. */
        val channel: Int,
        val uid: ByteArray,
        val atqa: ByteArray?,
        val sak: Int?,
        val ats: ByteArray?,
    )

    /**
     * `[type][channel][uid length][uid][3 bytes][TLVs: 0x41 ATQA, 0x42 .. SAK, 0x43 ATS]`.
     * Returns `null` when even the identifier is not there; unknown or cut TLVs are skipped.
     */
    fun parseDetect(data: ByteArray): Target? {
        if (data.size < 3) return null
        val length = data[2].toInt() and 0xff
        if (length !in 1..10 || data.size < 3 + length) return null
        var atqa: ByteArray? = null
        var sak: Int? = null
        var ats: ByteArray? = null
        var at = 3 + length + 3
        while (at + 2 <= data.size) {
            val tag = data[at].toInt() and 0xff
            val size = data[at + 1].toInt() and 0xff
            if (at + 2 + size > data.size) break
            val value = data.copyOfRange(at + 2, at + 2 + size)
            when (tag) {
                0x41 -> atqa = value
                0x42 -> sak = value.lastOrNull()?.let { it.toInt() and 0xff }
                0x43 -> ats = value
            }
            at += 2 + size
        }
        return Target(data[0].toInt() and 0xff, data[1].toInt() and 0xff, data.copyOfRange(3, 3 + length), atqa, sak, ats)
    }

    /**
     * Opens the reader, waits up to [waitMs] for one card and runs [block] with it. The card is
     * released and the reader closed whatever happens. Blocking; never call it on the main thread.
     *
     * @throws ReaderException when no single card could be selected
     */
    fun <T> read(
        client: PosilClient,
        waitMs: Long = 30_000,
        pollMs: Long = 500,
        cancelled: () -> Boolean = { false },
        block: (Target, ApduChannel) -> T,
    ): T = client.session {
        // A reader left open by a previous client would make OPEN fail; any result is fine here.
        try {
            client.request(Posil.PICC_CLOSE, timeoutMs = 3_000)
        } catch (e: PosilException) {
            if (e.reason != PosilException.Reason.TIMEOUT) throw e
        }
        pause(SETTLE_MS)
        val opened = client.request(Posil.PICC_OPEN)
        if (!opened.ok) {
            throw ReaderException(ReaderException.Problem.OPEN_FAILED, "PICC_OPEN error ${opened.error} code ${opened.body.code}")
        }
        var target: Target? = null
        try {
            val deadline = System.nanoTime() + waitMs * 1_000_000
            while (target == null) {
                if (cancelled()) throw ReaderException(ReaderException.Problem.CANCELLED, "cancelled")
                val reply = client.request(Posil.PICC_DETECT, ParcelOut().ints(0).toByteArray())
                val data = reply.body.data
                when {
                    reply.ok && data != null -> target = parseDetect(data)
                        ?: throw ReaderException(ReaderException.Problem.UNREADABLE, "card info of ${data.size} bytes")
                    reply.body.code == CODE_SEVERAL_CARDS ->
                        throw ReaderException(ReaderException.Problem.SEVERAL_CARDS, "several cards in the field")
                    System.nanoTime() >= deadline ->
                        throw ReaderException(ReaderException.Problem.NO_CARD, "no card in $waitMs ms")
                    else -> pause(pollMs)
                }
            }
            block(target, Apdu.channel(client, Posil.PICC_APDU))
        } finally {
            // Cleanup must not hide the result or the original failure.
            target?.let {
                runCatching { client.request(Posil.PICC_REMOVE, ParcelOut().ints(REMOVE, it.channel).toByteArray(), 3_000) }
            }
            runCatching { client.request(Posil.PICC_CLOSE, timeoutMs = 3_000) }
        }
    }

    private fun pause(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ReaderException(ReaderException.Problem.CANCELLED, "interrupted")
        }
    }
}

/** The contact chip reader, customer slot. Sequences from the firmware guide, ICC.md §3. */
object Icc {
    private const val CUSTOMER_SLOT: Byte = 0

    /**
     * If a card is in the chip slot, powers it and runs [block] with its ATR; returns `null`
     * without waiting when the slot is empty. The card is powered down whatever happens.
     *
     * @throws ReaderException when a card is present but does not answer the reset
     */
    fun <T : Any> readIfPresent(
        client: PosilClient,
        allowPinVerify: Boolean = false,
        slot: Byte = CUSTOMER_SLOT,
        slotParams: ByteArray = ByteArray(0),
        block: (atr: ByteArray, ApduChannel) -> T,
    ): T? = client.session {
        val selected = client.request(
            Posil.ICC_SELECT_SLOT,
            ParcelOut().bytes(byteArrayOf(slot) + slotParams).toByteArray(),
        )
        if (!selected.ok) return@session null
        try {
            // Any non-zero code means "no card": the code for an empty slot is not documented.
            if (!client.request(Posil.ICC_DETECT).ok) return@session null
            val opened = client.request(Posil.ICC_OPEN)
            val atr = opened.body.data
            if (!opened.ok || atr == null) {
                throw ReaderException(ReaderException.Problem.OPEN_FAILED, "ICC_OPEN error ${opened.error} code ${opened.body.code}")
            }
            block(atr, Apdu.channel(client, Posil.ICC_APDU, allowPinVerify))
        } finally {
            runCatching { client.request(Posil.ICC_CLOSE, timeoutMs = 3_000) }
            if (slot != CUSTOMER_SLOT) {
                // OEM rule: re-select the customer slot after probing/using a SAM socket.
                runCatching {
                    client.request(Posil.ICC_SELECT_SLOT, ParcelOut().bytes(byteArrayOf(CUSTOMER_SLOT)).toByteArray())
                }
            }
        }
    }
}
