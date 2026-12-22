package cc.lab217.labmaster

import android.net.LocalSocket
import android.net.LocalSocketAddress
import cc.iwakura.total3.posil.Apdu
import cc.iwakura.total3.posil.ParcelOut
import cc.iwakura.total3.posil.Picc
import cc.iwakura.total3.posil.Posil
import cc.iwakura.total3.posil.PosilClient
import cc.iwakura.total3.posil.PosilException
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Stateful card bridge for apps the image does not admit to `posrelay` (EMVy Controller for the
 * TPV runs in the untrusted_app domain and reaches the readers through Lab Master's agent on
 * 127.0.0.1:9091).
 *
 * Unlike the one-shot `icc`/`picc` ops, an EMV exploration is adaptive: the next APDU depends on
 * the previous answer. So [open] keeps the POSIL connection and the card session alive, [apdu]
 * exchanges one or more commands on it, and [close] releases the card.
 *
 * Policy: card sessions (icc/picc) follow the shared card gate [Apdu.refusal] (PIN commands and
 * INTERNAL AUTHENTICATE / GENERATE AC stay refused; an offline plaintext VERIFY is allowed on a
 * card session — chip or contactless — when the caller opened it with `allow_pin`, still only the
 * `00 20 00 80 08 <block>` shape). SAM sessions are raw administration, exactly like the existing
 * `sam` op. Track data and answers are never logged.
 */
object CardBridge {
    class Open(
        val sid: String,
        val reader: String,          // "icc" | "picc" | "sam"
        val client: PosilClient,
        val socket: LocalSocket,
        val allowPin: Boolean,
        val channel: Int,            // PICC logical channel to release the card
        val slot: Int,               // SAM slot to restore (0 for cards)
        val keepalive: Thread,
        @Volatile var closed: Boolean = false,
    )

    private val sessions = ConcurrentHashMap<String, Open>()
    private const val PICC_SETTLE_MS = 200L

    fun hex(b: ByteArray?): String = b?.joinToString("") { "%02X".format(it.toInt() and 0xFF) } ?: ""

    fun bytes(text: String): ByteArray {
        val clean = text.filter { it.isLetterOrDigit() }
        require(clean.length % 2 == 0) { "odd hex length" }
        return ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    private fun codeWord(r: PosilClient.Reply): String = "error=${r.error} code=0x%04X".format(r.body.code)

    private fun hangUp(socket: LocalSocket, client: PosilClient) {
        runCatching { socket.shutdownInput() }
        runCatching { socket.shutdownOutput() }
        runCatching { socket.close() }
        client.close()
    }

    private fun connectClient(): Pair<LocalSocket, PosilClient> {
        var attempt = 0
        while (true) {
            val socket = LocalSocket()
            try {
                socket.connect(LocalSocketAddress("posrelay", LocalSocketAddress.Namespace.RESERVED))
            } catch (e: IOException) {
                throw IllegalStateException("no access to posrelay: ${e.message}")
            }
            val client = PosilClient(socket.inputStream, socket.outputStream)
            try {
                // After any session the daemon refuses connections for some seconds; the relay
                // retries on its own, so wait for the greeting.
                client.start(greetingTimeoutMs = 20_000)
                return socket to client
            } catch (e: PosilException) {
                hangUp(socket, client)
                if (e.reason != PosilException.Reason.REJECTED || ++attempt >= 4) throw e
                Thread.sleep(400L * attempt)
            }
        }
    }

    private fun keepaliveOf(client: PosilClient): Thread = Thread({
        try {
            while (true) {
                Thread.sleep(20_000)
                client.request(Posil.SCREEN_STATE, ParcelOut().ints(1).toByteArray(), 3_000)
            }
        } catch (_: InterruptedException) {
        } catch (_: IOException) {
        } catch (_: PosilException) {
        }
    }, "card-keepalive").apply { isDaemon = true; start() }

    private fun pause(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
    }

    /** Parsed PICC_DETECT payload. Type A: ATQA + SAK; type B (0x42): ATQB in TLV 0x41. */
    private class Det(
        val type: Int, val channel: Int, val uid: ByteArray,
        val atqa: ByteArray?, val atqb: ByteArray?, val sak: Int?, val ats: ByteArray?,
    )

    private fun parseDetect(data: ByteArray): Det? {
        if (data.size < 3) return null
        val type = data[0].toInt() and 0xff
        val channel = data[1].toInt() and 0xff
        val length = data[2].toInt() and 0xff
        if (length !in 1..10 || data.size < 3 + length) return null
        var atqa: ByteArray? = null
        var atqb: ByteArray? = null
        var sak: Int? = null
        var ats: ByteArray? = null
        var at = 3 + length + 3
        while (at + 2 <= data.size) {
            val tag = data[at].toInt() and 0xff
            val size = data[at + 1].toInt() and 0xff
            if (at + 2 + size > data.size) break
            val value = data.copyOfRange(at + 2, at + 2 + size)
            if (type == 0x42) {
                // Type B: TLV 0x41 carries the ATQB (50 | PUPI | AppData | ProtocolInfo); 0x42 is not a SAK.
                if (tag == 0x41) atqb = value
            } else {
                when (tag) {
                    0x41 -> atqa = value
                    0x42 -> sak = value.lastOrNull()?.let { it.toInt() and 0xff }
                    0x43 -> ats = value
                }
            }
            at += 2 + size
        }
        return Det(type, channel, data.copyOfRange(3, 3 + length), atqa, atqb, sak, ats)
    }

    private fun targetJson(t: Det): JSONObject = JSONObject()
        .put("type", t.type)
        .put("uid", hex(t.uid))
        .put("atqa", hex(t.atqa))
        .put("atqb", hex(t.atqb))
        .put("sak", t.sak ?: -1)
        .put("ats", hex(t.ats))

    // ------------------------------------------------------------------------------------ open

    fun open(o: JSONObject): JSONObject {
        val reader = o.optString("reader", "icc")
        return when (reader) {
            "icc" -> openIcc(o.optBoolean("allow_pin", false))
            "picc" -> openPicc(o.optLong("wait_ms", 20_000), o.optBoolean("allow_pin", false))
            "sam" -> openSam(o.optInt("slot", 1), o.optString("slot_params", ""))
            "auto" -> openAny(o.optLong("wait_ms", 25_000), o.optBoolean("allow_pin", false))
            else -> JSONObject().put("ok", false).put("error", "unknown reader '$reader'")
        }
    }

    private fun keep(socket: LocalSocket, client: PosilClient, reader: String, allowPin: Boolean,
                     channel: Int, slot: Int): Open {
        val sid = UUID.randomUUID().toString().replace("-", "").take(10)
        val open = Open(sid, reader, client, socket, allowPin, channel, slot, keepaliveOf(client))
        sessions[sid] = open
        return open
    }

    private fun openIcc(allowPin: Boolean): JSONObject {
        val (socket, client) = connectClient()
        try {
            val selected = client.request(Posil.ICC_SELECT_SLOT, ParcelOut().bytes(byteArrayOf(0)).toByteArray())
            if (!selected.ok) {
                hangUp(socket, client)
                return JSONObject().put("ok", false).put("error", "SELECT_SLOT ${codeWord(selected)}")
            }
            if (!client.request(Posil.ICC_DETECT).ok) {
                runCatching { client.request(Posil.ICC_CLOSE, timeoutMs = 3_000) }
                hangUp(socket, client)
                return JSONObject().put("ok", false).put("error", "no_card")
            }
            val opened = client.request(Posil.ICC_OPEN)
            val atr = opened.body.data
            if (!opened.ok || atr == null) {
                runCatching { client.request(Posil.ICC_CLOSE, timeoutMs = 3_000) }
                hangUp(socket, client)
                return JSONObject().put("ok", false).put("error", "ICC_OPEN ${codeWord(opened)}")
            }
            val s = keep(socket, client, "icc", allowPin, 0, 0)
            return JSONObject().put("ok", true).put("sid", s.sid).put("reader", "icc").put("atr", hex(atr))
        } catch (e: Exception) {
            hangUp(socket, client)
            throw e
        }
    }

    private fun openPicc(waitMs: Long, allowPin: Boolean = false): JSONObject {
        val (socket, client) = connectClient()
        try {
            try { client.request(Posil.PICC_CLOSE, timeoutMs = 3_000) } catch (e: PosilException) {
                if (e.reason != PosilException.Reason.TIMEOUT) throw e
            }
            pause(PICC_SETTLE_MS)
            val opened = client.request(Posil.PICC_OPEN)
            if (!opened.ok) {
                hangUp(socket, client)
                return JSONObject().put("ok", false).put("error", "PICC_OPEN ${codeWord(opened)}")
            }
            val deadline = System.nanoTime() + waitMs * 1_000_000
            var target: Det? = null
            while (target == null) {
                val reply = client.request(Posil.PICC_DETECT, ParcelOut().ints(0).toByteArray())
                val data = reply.body.data
                when {
                    reply.ok && data != null -> {
                        target = parseDetect(data)
                        if (target == null) {
                            runCatching { client.request(Posil.PICC_CLOSE, timeoutMs = 3_000) }
                            hangUp(socket, client)
                            return JSONObject().put("ok", false).put("error", "unreadable detect (${data.size} B)")
                        }
                    }
                    reply.body.code == Picc.CODE_SEVERAL_CARDS -> {
                        runCatching { client.request(Posil.PICC_CLOSE, timeoutMs = 3_000) }
                        hangUp(socket, client)
                        return JSONObject().put("ok", false).put("error", "several_cards")
                    }
                    System.nanoTime() >= deadline -> {
                        runCatching { client.request(Posil.PICC_CLOSE, timeoutMs = 3_000) }
                        hangUp(socket, client)
                        return JSONObject().put("ok", false).put("error", "no_card")
                    }
                    else -> pause(500)
                }
            }
            val t = target!!
            val s = keep(socket, client, "picc", allowPin, t.channel, 0)
            return targetJson(t).put("ok", true).put("sid", s.sid).put("reader", "picc")
        } catch (e: Exception) {
            runCatching { client.request(Posil.PICC_CLOSE, timeoutMs = 3_000) }
            hangUp(socket, client)
            throw e
        }
    }

    private fun openSam(slot: Int, paramsHex: String): JSONObject {
        val params = if (paramsHex.isBlank()) ByteArray(0) else bytes(paramsHex)
        val (socket, client) = connectClient()
        try {
            val sel = client.request(Posil.ICC_SELECT_SLOT, ParcelOut().bytes(byteArrayOf(slot.toByte()) + params).toByteArray())
            if (!sel.ok) {
                hangUp(socket, client)
                return JSONObject().put("ok", false).put("error", "SELECT_SLOT ${codeWord(sel)}")
            }
            val det = client.request(Posil.ICC_DETECT)
            if (!det.ok) {
                runCatching { client.request(Posil.ICC_SELECT_SLOT, ParcelOut().bytes(byteArrayOf(0)).toByteArray()) }
                hangUp(socket, client)
                return JSONObject().put("ok", false).put("error", "sin tarjeta (${codeWord(det)})")
            }
            val open = client.request(Posil.ICC_OPEN)
            if (!open.ok) {
                runCatching { client.request(Posil.ICC_SELECT_SLOT, ParcelOut().bytes(byteArrayOf(0)).toByteArray()) }
                hangUp(socket, client)
                return JSONObject().put("ok", false).put("error", "ICC_OPEN ${codeWord(open)}")
            }
            val s = keep(socket, client, "sam", false, 0, slot)
            return JSONObject().put("ok", true).put("sid", s.sid).put("reader", "sam").put("slot", slot).put("atr", hex(open.body.data))
        } catch (e: Exception) {
            hangUp(socket, client)
            throw e
        }
    }

    /** Track TLV payload (tags 1..3) → the three track strings (printable ASCII, empty when absent). */
    private fun tracksOf(data: ByteArray): Array<String> {
        val out = arrayOf("", "", "")
        var at = 0
        while (at + 2 <= data.size) {
            val tag = data[at].toInt() and 0xff
            var length = data[at + 1].toInt() and 0xff
            at += 2
            if (length == 0x81 || length == 0x82) {
                val count = length and 3
                length = 0
                repeat(count) { if (at < data.size) length = (length shl 8) or (data[at++].toInt() and 0xff) }
            }
            if (at + length > data.size) break
            if (tag in 1..3 && length > 0) {
                val bytes = data.copyOfRange(at, at + length)
                out[tag - 1] = String(bytes, Charsets.US_ASCII).trimEnd('\u0000')
                bytes.fill(0)
            }
            at += length
        }
        return out
    }

    private fun hasTrackData(data: ByteArray): Boolean {
        // same criterion as Msr.hasTrackData: some non-empty track made of printable characters
        var found = false
        var at = 0
        while (at + 2 <= data.size) {
            val tag = data[at].toInt() and 0xff
            var length = data[at + 1].toInt() and 0xff
            at += 2
            if (length == 0x81 || length == 0x82) {
                val count = length and 3
                length = 0
                repeat(count) { if (at < data.size) length = (length shl 8) or (data[at++].toInt() and 0xff) }
            } else if (length >= 0x80) return false
            if (at + length > data.size) return false
            if (tag in 1..3 && length > 0) {
                found = true
                for (i in at until at + length) if (data[i] !in 0x20..0x7E) return false
            }
            at += length
        }
        return found
    }

    /**
     * Script-style auto open, the same window Sigint uses: open the contactless reader and the
     * magnetic stripe reader together and wait for whichever answers first. A contactless card
     * leaves its session open for APDUs; a swipe is returned as the three track strings and the
     * readers are closed.
     */
    private fun openAny(waitMs: Long, allowPin: Boolean = false): JSONObject {
        val (socket, client) = connectClient()
        var nfcReady = false
        var msrReady = false
        var target: Det? = null
        try {
            try { client.request(Posil.PICC_CLOSE, timeoutMs = 3_000) } catch (e: PosilException) {
                if (e.reason != PosilException.Reason.TIMEOUT) throw e
            }
            pause(PICC_SETTLE_MS)
            nfcReady = client.request(Posil.PICC_OPEN).ok
            msrReady = client.request(Posil.MAGCARD_OPEN).error == 0
            client.collectSwipes = true
            val deadline = System.nanoTime() + waitMs * 1_000_000
            var nextPicc = 0L
            var nextMsr = 0L
            while (true) {
                val now = System.nanoTime()
                if (nfcReady && now >= nextPicc) {
                    nextPicc = now + 400L * 1_000_000
                    val reply = client.request(Posil.PICC_DETECT, ParcelOut().ints(0).toByteArray())
                    val data = reply.body.data
                    if (reply.ok && data != null) {
                        target = parseDetect(data)
                        if (target != null) {
                            // contactless card: release the stripe reader, keep the card open
                            client.collectSwipes = false
                            runCatching { client.request(Posil.MAGCARD_CLOSE, timeoutMs = 3_000) }
                            while (true) (client.swipes.poll() ?: break).fill(0)
                            val t = target!!
                            val s = keep(socket, client, "picc", allowPin, t.channel, 0)
                            return targetJson(t).put("ok", true).put("sid", s.sid).put("reader", "picc").put("msr_ready", msrReady)
                        }
                    }
                }
                // swipe: poll MAGCARD_GET_DATA every second and the event queue every 60 ms
                var candidate: ByteArray? = null
                if (msrReady && now >= nextMsr) {
                    nextMsr = now + 1_000L * 1_000_000
                    val reply = client.request(Posil.MAGCARD_GET_DATA)
                    candidate = reply.body.data?.also { if (!reply.ok) it.fill(0) }?.takeIf { reply.ok }
                }
                if (candidate == null) {
                    candidate = try {
                        client.swipes.poll(60, java.util.concurrent.TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        null
                    }
                }
                if (candidate != null) {
                    if (hasTrackData(candidate)) {
                        val tracks = tracksOf(candidate)
                        candidate.fill(0)
                        client.collectSwipes = false
                        runCatching { client.request(Posil.MAGCARD_CLOSE, timeoutMs = 3_000) }
                        runCatching { client.request(Posil.PICC_CLOSE, timeoutMs = 3_000) }
                        while (true) (client.swipes.poll() ?: break).fill(0)
                        hangUp(socket, client)
                        val arr = JSONArray()
                        tracks.forEach { arr.put(it) }
                        return JSONObject().put("ok", true).put("reader", "msr").put("tracks", arr)
                    }
                    candidate.fill(0)
                }
                if (System.nanoTime() >= deadline) {
                    runCatching { client.request(Posil.MAGCARD_CLOSE, timeoutMs = 3_000) }
                    runCatching { client.request(Posil.PICC_CLOSE, timeoutMs = 3_000) }
                    hangUp(socket, client)
                    return JSONObject().put("ok", false).put("error", "no_card")
                }
            }
        } catch (e: Exception) {
            client.collectSwipes = false
            runCatching { client.request(Posil.MAGCARD_CLOSE, timeoutMs = 3_000) }
            runCatching { client.request(Posil.PICC_CLOSE, timeoutMs = 3_000) }
            hangUp(socket, client)
            throw e
        }
    }

    // ------------------------------------------------------------------------------------ apdu

    fun apdu(o: JSONObject): JSONObject {
        val sid = o.optString("sid")
        val s = sessions[sid] ?: return JSONObject().put("ok", false).put("error", "sesión desconocida (¿se reinició el agente?)")
        val arr = o.optJSONArray("apdus") ?: JSONArray()
        val lines = JSONArray()
        for (i in 0 until arr.length()) {
            val req = arr.getString(i)
            val item = JSONObject()
            val cmd = try {
                bytes(req)
            } catch (e: Exception) {
                item.put("req", req).put("error", "APDU ${i + 1}: ${e.message}")
                lines.put(item)
                return JSONObject().put("ok", true).put("sid", sid).put("lines", lines)
            }
            item.put("req", hex(cmd))
            if (s.reader != "sam") {
                // allow_pin enables only the plaintext offline VERIFY pattern (00 20 00 80 08 <block>)
                // on a card session: the chip (Chip + NIP) or a contactless app that accepts it.
                val refusal = Apdu.refusal(cmd, allowPinVerify = s.allowPin && s.reader != "sam")
                if (refusal != null) {
                    item.put("error", "refused: $refusal")
                    lines.put(item)
                    return JSONObject().put("ok", true).put("sid", sid).put("lines", lines)
                }
            }
            val command = if (s.reader == "picc") Posil.PICC_APDU else Posil.ICC_APDU
            try {
                val reply = s.client.request(command, ParcelOut().bytes(cmd).toByteArray(), 5_000)
                val data = reply.body.data
                if (reply.ok && data != null && data.size >= 2) {
                    item.put("rsp", hex(data))
                } else if (data == null && reply.error == 0) {
                    item.put("silent", true)
                } else {
                    item.put("error", codeWord(reply))
                }
            } catch (e: Exception) {
                item.put("error", (e.javaClass.simpleName + ": " + (e.message ?: "")).trim())
            }
            lines.put(item)
            if (item.has("error") || item.has("silent")) break
        }
        return JSONObject().put("ok", true).put("sid", sid).put("lines", lines)
    }

    // ----------------------------------------------------------------------------------- close

    fun close(sid: String): JSONObject {
        val s = sessions.remove(sid) ?: return JSONObject().put("ok", true).put("already", true)
        s.closed = true
        runCatching { s.keepalive.interrupt() }
        try {
            when (s.reader) {
                "picc" -> {
                    runCatching {
                        s.client.request(Posil.PICC_REMOVE, ParcelOut().ints('R'.code, s.channel).toByteArray(), 3_000)
                    }
                    runCatching { s.client.request(Posil.PICC_CLOSE, timeoutMs = 3_000) }
                }
                "sam" -> {
                    runCatching { s.client.request(Posil.ICC_CLOSE, timeoutMs = 3_000) }
                    runCatching {
                        s.client.request(Posil.ICC_SELECT_SLOT, ParcelOut().bytes(byteArrayOf(0)).toByteArray())
                    }
                }
                else -> runCatching { s.client.request(Posil.ICC_CLOSE, timeoutMs = 3_000) }
            }
        } finally {
            hangUp(s.socket, s.client)
        }
        return JSONObject().put("ok", true)
    }

    /** Close every open session (agent stopped or restarted). */
    fun closeAll() {
        for (sid in sessions.keys.toList()) runCatching { close(sid) }
    }
}
