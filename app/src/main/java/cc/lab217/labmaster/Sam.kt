package cc.lab217.labmaster

import android.net.LocalSocket
import android.net.LocalSocketAddress
import cc.iwakura.total3.posil.ParcelOut
import cc.iwakura.total3.posil.Posil
import cc.iwakura.total3.posil.PosilClient
import cc.iwakura.total3.posil.PosilException

/**
 * SAM / PSAM sockets (slots 1..4) through POSIL: detect (SELECT_SLOT + DETECT), open for the ATR
 * and raw APDU exchange.
 *
 * These are the terminal's security modules, not payment cards: the APDU gate of [Apdu] (which
 * blocks PIN/authentication instructions for cards) does not apply here — the caller is
 * explicitly administering the SAM and is responsible for the commands sent (a write can change
 * its keys or state). The relay serves one client at a time: the connection is held only for the
 * operation, and slot 0 (customer chip) is always re-selected at the end.
 */
object Sam {
    const val FIRST = 1
    const val LAST = 4

    data class Slot(
        val n: Int,
        val available: Boolean,
        val present: Boolean,
        val open: Boolean,
        val atr: String,
        val note: String,
    )

    data class Line(val req: String, val rsp: String)

    data class Session(
        val slot: Int,
        val atr: String,
        val lines: List<Line>,
        val error: String?,
    )

    fun hex(b: ByteArray?): String = b?.joinToString("") { "%02X".format(it) } ?: ""

    fun bytes(text: String): ByteArray {
        val clean = text.filter { it.isLetterOrDigit() }
        require(clean.length % 2 == 0) { "hex impar" }
        return ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    private fun <T> withClient(block: (PosilClient) -> T): T {
        var attempt = 0
        while (true) {
            val socket = LocalSocket()
            socket.connect(LocalSocketAddress("posrelay", LocalSocketAddress.Namespace.RESERVED))
            val client = PosilClient(socket.inputStream, socket.outputStream)
            try {
                try {
                    client.start(greetingTimeoutMs = 20_000)
                } catch (e: PosilException) {
                    if (e.reason != PosilException.Reason.REJECTED || ++attempt >= 4) throw e
                    Thread.sleep(400L * attempt)
                    continue
                }
                return block(client)
            } finally {
                runCatching { socket.shutdownInput() }
                runCatching { socket.shutdownOutput() }
                runCatching { socket.close() }
                client.close()
            }
        }
    }

    private fun selectSlot(client: PosilClient, slot: Int, params: ByteArray) =
        client.request(Posil.ICC_SELECT_SLOT, ParcelOut().bytes(byteArrayOf(slot.toByte()) + params).toByteArray())

    private fun codeWord(r: PosilClient.Reply): String = "error=${r.error} code=0x%04X".format(r.body.code)

    /** SELECT_SLOT + DETECT (+ OPEN for the ATR). Leaves slot 0 selected. */
    fun probe(slot: Int, paramsHex: String = ""): Slot {
        val params = if (paramsHex.isBlank()) ByteArray(0) else bytes(paramsHex)
        return withClient { client ->
            try {
                val sel = selectSlot(client, slot, params)
                if (!sel.ok) {
                    Slot(slot, available = false, present = false, open = false, atr = "", note = "slot no disponible (${codeWord(sel)})")
                } else {
                    val det = client.request(Posil.ICC_DETECT)
                    if (!det.ok) {
                        Slot(slot, available = true, present = false, open = false, atr = "", note = "vacío (${codeWord(det)})")
                    } else {
                        val op = client.request(Posil.ICC_OPEN)
                        if (!op.ok) {
                            Slot(slot, available = true, present = true, open = false, atr = "", note = "presente · ICC_OPEN ${codeWord(op)}")
                        } else {
                            runCatching { client.request(Posil.ICC_CLOSE, timeoutMs = 3_000) }
                            val atr = hex(op.body.data)
                            Slot(slot, available = true, present = true, open = true, atr = atr, note = "presente · ATR $atr")
                        }
                    }
                }
            } finally {
                runCatching { selectSlot(client, 0, ByteArray(0)) }
            }
        }
    }

    fun probeAll(paramsHex: String = ""): List<Slot> = (FIRST..LAST).map { probe(it, paramsHex) }

    /**
     * SELECT_SLOT then OPEN with no DETECT in between (the OEM PSAM reader only detects after
     * open). Useful when DETECT-before-OPEN is what makes OPEN fail.
     */
    fun openOnly(slot: Int, paramsHex: String = ""): Slot {
        val params = if (paramsHex.isBlank()) ByteArray(0) else bytes(paramsHex)
        return withClient { client ->
            try {
                val sel = selectSlot(client, slot, params)
                if (!sel.ok) {
                    Slot(slot, available = false, present = false, open = false, atr = "", note = "slot no disponible (${codeWord(sel)})")
                } else {
                    val op = client.request(Posil.ICC_OPEN)
                    if (!op.ok) {
                        Slot(slot, available = true, present = false, open = false, atr = "", note = "ICC_OPEN(no detect) ${codeWord(op)}")
                    } else {
                        runCatching { client.request(Posil.ICC_CLOSE, timeoutMs = 3_000) }
                        val atr = hex(op.body.data)
                        Slot(slot, available = true, present = true, open = true, atr = atr, note = "ATR $atr (sin detect)")
                    }
                }
            } finally {
                runCatching { selectSlot(client, 0, ByteArray(0)) }
            }
        }
    }


    /** Open the SAM, send the APDUs and close. Leaves slot 0 selected. */
    fun transact(slot: Int, apdus: List<String>, paramsHex: String = ""): Session {
        val params = if (paramsHex.isBlank()) ByteArray(0) else bytes(paramsHex)
        return withClient { client ->
            val lines = ArrayList<Line>()
            var atr = ""
            try {
                val sel = selectSlot(client, slot, params)
                if (!sel.ok) {
                    return@withClient Session(slot, "", lines, "SELECT_SLOT ${codeWord(sel)}")
                }
                val det = client.request(Posil.ICC_DETECT)
                if (!det.ok) {
                    return@withClient Session(slot, "", lines, "sin tarjeta (${codeWord(det)})")
                }
                val op = client.request(Posil.ICC_OPEN)
                if (!op.ok) {
                    return@withClient Session(slot, "", lines, "ICC_OPEN ${codeWord(op)}")
                }
                atr = hex(op.body.data)
                for ((i, h) in apdus.withIndex()) {
                    val cmd = try {
                        bytes(h)
                    } catch (e: Exception) {
                        return@withClient Session(slot, atr, lines, "APDU ${i + 1}: ${e.message}")
                    }
                    val r = client.request(Posil.ICC_APDU, ParcelOut().bytes(cmd).toByteArray())
                    val rsp = hex(r.body.data)
                    val text = if (r.ok) rsp else "${codeWord(r)} $rsp".trim()
                    lines.add(Line(hex(cmd), text))
                }
                Session(slot, atr, lines, null)
            } catch (e: Exception) {
                Session(slot, atr, lines, e.message ?: e.javaClass.simpleName)
            } finally {
                runCatching { client.request(Posil.ICC_CLOSE, timeoutMs = 3_000) }
                runCatching { selectSlot(client, 0, ByteArray(0)) }
            }
        }
    }
}
