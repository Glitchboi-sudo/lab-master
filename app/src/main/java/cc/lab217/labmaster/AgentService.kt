package cc.lab217.labmaster

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Log
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.IBinder
import cc.iwakura.total3.posil.Icc
import cc.iwakura.total3.posil.PedInspect
import cc.iwakura.total3.posil.Msr
import cc.iwakura.total3.posil.ParcelOut
import cc.iwakura.total3.posil.Picc
import cc.iwakura.total3.posil.Posil
import cc.iwakura.total3.posil.PosilClient
import cc.iwakura.total3.posil.PosilException
import cc.iwakura.total3.posil.Printer
import cc.iwakura.total3.posil.ReaderException
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Local lab endpoint on 127.0.0.1:9091 (adb forward). Line-delimited JSON in, one JSON line out.
 * Only the POSIL commands the shared client allows: PED/PIN/key ids stay out (posrelay blocks
 * them anyway). One request at a time: the relay serves one client per connection.
 */
class AgentService : Service() {
    companion object {
        @Volatile var running = false
        const val PORT = 9091
        private const val TAG = "LabMasterAgent"
        private const val CHANNEL = "agent"
        private const val NOTIF = 41

        /** POSIL ids the lab probe op may send: card-reader open/detect/close/exchange only. */
        internal val PROBE_IDS = setOf(
            64, 65, 67, 68,                    // PICC open/detect/remove/close
            69, 70, 71, 72, 73, 74, 75,        // M1 auth/read/write/operate, raw, VICC, MIFARE
            192, 193, 194, 195,                // FeliCa open/detect/exchange/close
            196, 197, 198, 199,                // VICC_FM open/detect/exchange/close
        )

        internal const val ROOTD_DOWN = "labrootd no responde en 127.0.0.1:9092 (arráncalo: cd /data/local/tmp/lab && ./labrootd)"

        /** Valid [opSim] commands: no shell metacharacters, bounded length. */
        internal fun validSimCmd(cmd: String): Boolean =
            cmd.isNotEmpty() && cmd.length <= 200 && cmd.matches(Regex("[A-Za-z0-9 ._:=/-]+"))

        private val PROBE_STEP_FIELDS = setOf("cmd", "preint", "ints", "bytes", "seq", "wait_ms", "timeout_ms")

        /** One validated probe step: [args] and bounded waits, or [error]. */
        internal class ProbeStep(
            val args: ByteArray = ByteArray(0),
            val waitMs: Long = 0,
            val timeoutMs: Long = 5_000,
            val error: String? = null,
        )

        private fun hexToBytes(text: String): ByteArray {
            val clean = text.filter { it.isLetterOrDigit() }
            require(clean.length % 2 == 0) { "odd hex length" }
            return ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }

        internal fun parseProbeStep(st: JSONObject): ProbeStep {
            val unknown = st.keys().asSequence().filterNot { it in PROBE_STEP_FIELDS }.toList()
            if (unknown.isNotEmpty()) {
                return ProbeStep(error = "unknown step field: ${unknown.joinToString(", ")} (use bytes/ints/preint)")
            }
            val waitMs = st.optLong("wait_ms", 0)
            if (waitMs !in 0..5_000) return ProbeStep(error = "wait_ms out of range (0..5000): $waitMs")
            val timeoutMs = st.optLong("timeout_ms", 5_000)
            if (timeoutMs !in 100..10_000) return ProbeStep(error = "timeout_ms out of range (100..10000): $timeoutMs")
            val args = try {
                when {
                    st.has("seq") -> {
                        // Free-order sequence for commands whose AIDL writes several ints/arrays
                        // (M1_KEY_AUTH: int keyType, int blk, bytes key, bytes serial).
                        val seq = st.getJSONArray("seq")
                        val p = ParcelOut()
                        for (j in 0 until seq.length()) {
                            val part = seq.getJSONObject(j)
                            val keys = part.keys().asSequence().toSet()
                            require(keys == setOf("i") || keys == setOf("b")) {
                                "bad seq item (need i or b): $part"
                            }
                            when {
                                part.has("i") -> p.int(part.getInt("i"))
                                else -> p.bytes(hexToBytes(part.getString("b")))
                            }
                        }
                        p.toByteArray()
                    }
                    st.has("preint") || st.has("ints") || st.has("bytes") -> {
                        val p = ParcelOut()
                        if (st.has("preint")) p.int(st.getInt("preint"))
                        if (st.has("ints")) {
                            val a = st.getJSONArray("ints")
                            p.ints(*IntArray(a.length()) { a.getInt(it) })
                        }
                        if (st.has("bytes")) p.bytes(hexToBytes(st.getString("bytes")))
                        p.toByteArray()
                    }
                    else -> ByteArray(0)
                }
            } catch (e: Exception) {
                return ProbeStep(error = "bad step arguments: " + (e.message ?: e.javaClass.simpleName))
            }
            return ProbeStep(args, waitMs, timeoutMs)
        }
    }

    private var server: ServerSocket? = null
    private var thread: Thread? = null
    private val lock = Any()

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Agente POSIL", NotificationManager.IMPORTANCE_LOW))
        val notification: Notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("Lab Master")
            .setContentText("agente POSIL en 127.0.0.1:$PORT")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
        startForeground(NOTIF, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        running = true
        thread = Thread({ serve() }, "agent").apply { isDaemon = true; start() }
        Log.i(TAG, "agent listening on 127.0.0.1:$PORT")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        running = false
        runCatching { CardBridge.closeAll() }
        runCatching { server?.close() }
        thread?.interrupt()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun serve() {
        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT))
            server = ss
            while (running) {
                val socket = try { ss.accept() } catch (e: IOException) { break }
                Thread({ handle(socket) }, "agent-conn").apply { isDaemon = true; start() }
            }
        } catch (e: Exception) {
            Log.e(TAG, "server stopped: ${e.message}")
            running = false
        }
    }

    private fun handle(socket: Socket) {
        try {
            socket.use { s ->
                s.soTimeout = 180_000
                val reader = s.getInputStream().bufferedReader(Charsets.UTF_8)
                val line = reader.readLine() ?: return
                val answer = synchronized(lock) { dispatch(line) }
                s.getOutputStream().write((answer + "\n").toByteArray(Charsets.UTF_8))
                s.getOutputStream().flush()
            }
        } catch (e: Exception) {
            Log.w(TAG, "conn: ${e.message}")
        }
    }

    private fun dispatch(line: String): String {
        return try {
            val o = JSONObject(line)
            val op = o.optString("op")
            Log.i(TAG, "op=$op")
            val res: JSONObject = when (op) {
                "status" -> JSONObject().put("ok", true).put("agent", true).put("port", PORT)
                "sp" -> opSp()
                "ped" -> opPed(o)
                "screen" -> opScreen(o.optBoolean("on", true))
                "icc" -> opIcc(o)
                "sams" -> opSams(o)
                "sam" -> opSam(o)
                "samopen" -> opSamOpen(o)
                "picc" -> opPicc(o)
                "probe" -> opProbe(o)
                "msr" -> opMsr(o)
                "cardopen" -> CardBridge.open(o)
                "cardapdu" -> CardBridge.apdu(o)
                "cardclose" -> CardBridge.close(o.optString("sid"))
                "sim" -> opSim(o)
                "print" -> opPrint(o)
                else -> JSONObject().put("ok", false).put("error", "unknown op '$op'")
            }
            if (!res.has("ok")) res.put("ok", true)
            res.toString()
        } catch (e: Throwable) {
            JSONObject().put("ok", false)
                .put("error", (e.javaClass.simpleName + ": " + (e.message ?: "")).trim())
                .toString()
        }
    }

    // ------------------------------------------------------------------------------ sim / rootd

    /**
     * SIM/USIM reads: forwards to labrootd (root, 127.0.0.1:9092, `sim <cmd>`), which runs the
     * app_process helper (rootd/simhelper). `cmd` is validated to [A-Za-z0-9 ._:=/-].
     */
    private fun opSim(o: JSONObject): JSONObject {
        val cmd = o.optString("cmd", "info").trim()
        if (!validSimCmd(cmd)) {
            return JSONObject().put("ok", false).put("error", "cmd no válido (solo [A-Za-z0-9 ._:=/-])")
        }
        val raw = try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", 9092), 1200)
                s.soTimeout = 60_000
                s.getOutputStream().write("sim $cmd\n".toByteArray(Charsets.UTF_8))
                s.getOutputStream().flush()
                val sb = StringBuilder()
                val r = s.getInputStream().bufferedReader(Charsets.UTF_8)
                while (sb.length < 200_000) {
                    val ch = r.read()
                    if (ch < 0 || ch == '\n'.code) break
                    sb.append(ch.toChar())
                }
                sb.toString()
            }
        } catch (e: Exception) {
            return JSONObject().put("ok", false).put("error", ROOTD_DOWN)
        }
        return try {
            JSONObject(raw)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", "respuesta de rootd: " + raw.take(200))
        }
    }

    // ------------------------------------------------------------------------------ posil plumbing

    private fun connect(): LocalSocket = LocalSocket().apply {
        connect(LocalSocketAddress("posrelay", LocalSocketAddress.Namespace.RESERVED))
    }

    private fun hangUp(socket: LocalSocket) {
        try { socket.shutdownInput() } catch (_: IOException) {}
        try { socket.shutdownOutput() } catch (_: IOException) {}
        try { socket.close() } catch (_: IOException) {}
    }

    private fun <T> withClient(block: (PosilClient) -> T): T {
        var attempt = 0
        while (true) {
            val socket = connect()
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
                hangUp(socket)
                client.close()
            }
        }
    }

    // ----------------------------------------------------------------------------------- operations

    private fun opSp(): JSONObject = withClient { client ->
        val candidates = listOf(
            ParcelOut().ints(1).toByteArray(),
            ParcelOut().ints(0).toByteArray(),
            ByteArray(0),
        )
        var last: JSONObject? = null
        for (args in candidates) {
            val reply = try { client.request(Posil.GET_SP_STATUS, args, 3_000) } catch (e: PosilException) { continue }
            val ints = reply.body.ints?.joinToString(",") ?: ""
            val obj = JSONObject().put("ok", reply.ok).put("ints", ints).put("error", reply.error).put("code", reply.body.code)
            if (reply.ok) return@withClient obj
            last = obj
        }
        last ?: JSONObject().put("ok", false).put("error", "no reply")
    }

    // ----------------------------------------------------------------------------- ped (query)

    /**
     * PED inventory: what the secure processor holds and whether it is healthy. Query-only by
     * construction — see [PedInspect], whose id list is the gate. KCV and KSN identify a key
     * without revealing it, and the KSN travels in the clear in every transaction anyway.
     *
     * `{"op":"ped","what":"version"|"selfcheck"|"inventory", "mask":16, "indices":16, "groups":10}`
     */
    private fun hexOf(bytes: ByteArray): String = bytes.joinToString("") { "%02X".format(it) }

    private fun opPed(o: JSONObject): JSONObject {
        // These go straight to /dev/socket/posild through labrootd: posrelay refuses every PED
        // id (63, 86, 128-157, 241, 65528-65535) with REQUEST_NOT_SUPPORTED for apps.
        val what = o.optString("what", "inventory")
        return try {
            when (what) {
                "version" -> PedOps.version()
                "selfcheck" -> PedOps.selfCheck(o.optInt("mask", 16))
                "random" -> PedOps.random(o.optInt("len", 8))
                "kcv" -> PedOps.kcv(o.optInt("type", 7), o.optInt("index", 1))
                "ksn" -> PedOps.ksn(o.optInt("group", 1))
                "inventory" -> PedOps.inventory(o.optInt("maxIndex", 8), o.optInt("maxGroup", 16))
                "mac" -> PedOps.macDukpt(
                    o.optInt("group", 1), o.optInt("mode", 0),
                    PedOps.unhex(o.optString("data", "12345678")),
                )
                "dukpt" -> PedOps.dukptDes(
                    o.optInt("group", 1), o.optInt("type", 0),
                    PedOps.unhex(o.optString("iv", "")), o.optInt("mode", 0),
                    PedOps.unhex(o.optString("data", "12345678")),
                )
                "calcdes" -> PedOps.calcDes(
                    o.optInt("type", 7), o.optInt("index", 1), o.optInt("mode", 1),
                    PedOps.unhex(o.optString("data", "0000000000000000")),
                )
                "pinblock" -> PedOps.pinBlock(
                    o.optInt("fetch", 2), o.optInt("index", 1), o.optInt("fmt", 32),
                    o.optInt("timeout", 15_000),
                    PedOps.unhex(o.optString("data", "")),
                    o.optString("lens", "4"), o.optInt("rotation", 0),
                )
                "verifyplain" -> PedOps.verifyPlainPin(
                    o.optInt("slot", 1), o.optInt("mode", 0), o.optInt("timeout", 15_000),
                    o.optString("lens", "4"), o.optInt("rotation", 0),
                )
                "raw" -> PedOps.raw(
                    o.optInt("cmd", 16), PedOps.unhex(o.optString("args", "")), o.optInt("timeout", 3_000),
                )
                else -> JSONObject().put("ok", false).put("error", "unknown ped what '$what'")
            }
        } catch (e: PedOps.RootdDown) {
            JSONObject().put("ok", false).put("error", e.message)
        } catch (e: PedOps.NoReply) {
            JSONObject().put("ok", false).put("error", e.message)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", "ped: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun opScreen(on: Boolean): JSONObject = withClient { client ->
        val reply = client.request(Posil.SCREEN_STATE, ParcelOut().ints(if (on) 1 else 0).toByteArray(), 3_000)
        JSONObject().put("ok", reply.ok).put("error", reply.error).put("code", reply.body.code)
    }

    private fun ByteArray.hex(): String = joinToString("") { "%02X".format(it) }

    private fun apdus(o: JSONObject): List<String> {
        val arr = o.optJSONArray("apdus") ?: return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) out.add(arr.getString(i))
        return out
    }

    private fun exchangeAll(channel: cc.iwakura.total3.posil.ApduChannel, commands: List<String>): JSONArray {
        val list = JSONArray()
        for (cmdHex in commands) {
            val cmd = hexToBytes(cmdHex)
            val item = JSONObject().put("req", cmd.hex())
            val rsp = try {
                channel.exchange(cmd)
            } catch (e: Exception) {
                item.put("error", e.message ?: e.javaClass.simpleName)
                list.put(item)
                return list
            }
            if (rsp == null) {
                item.put("silent", true)
                list.put(item)
                break
            }
            item.put("rsp", rsp.hex())
            list.put(item)
        }
        return list
    }

    private fun opIcc(o: JSONObject): JSONObject {
        val cmds = apdus(o)
        val allowPin = o.optBoolean("allow_pin", false)
        val slot = o.optInt("slot", 0).toByte()
        val slotParams = o.optString("slot_params", "").let { if (it.isEmpty()) ByteArray(0) else hexToBytes(it) }
        return withClient { client ->
            val res = Icc.readIfPresent(client, allowPinVerify = allowPin, slot = slot, slotParams = slotParams) { atr, channel ->
                JSONObject().put("atr", atr.hex()).put("transcript", exchangeAll(channel, cmds))
            }
            res ?: JSONObject().put("ok", false).put("error", "no_card")
        }
    }

    private fun opSams(o: JSONObject): JSONObject {
        val params = o.optString("slot_params", "")
        return try {
            val arr = JSONArray()
            for (s in Sam.probeAll(params)) {
                arr.put(
                    JSONObject().put("slot", s.n).put("available", s.available).put("present", s.present)
                        .put("open", s.open).put("atr", s.atr).put("note", s.note)
                )
            }
            JSONObject().put("ok", true).put("slots", arr)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
        }
    }

    private fun opSam(o: JSONObject): JSONObject {
        val slot = o.optInt("slot", 1)
        val cmds = apdus(o)
        val params = o.optString("slot_params", "")
        return try {
            val r = Sam.transact(slot, cmds, params)
            val lines = JSONArray()
            for (l in r.lines) lines.put(JSONObject().put("req", l.req).put("rsp", l.rsp))
            val res = JSONObject().put("ok", r.error == null).put("slot", slot).put("atr", r.atr).put("lines", lines)
            if (r.error != null) res.put("error", r.error)
            res
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
        }
    }

    private fun opSamOpen(o: JSONObject): JSONObject {
        val slot = o.optInt("slot", 1)
        val params = o.optString("slot_params", "")
        return try {
            val s = Sam.openOnly(slot, params)
            JSONObject().put("ok", true).put("slot", s.n).put("open", s.open).put("atr", s.atr).put("note", s.note)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
        }
    }

    private fun opPicc(o: JSONObject): JSONObject {
        val cmds = apdus(o)
        val waitMs = o.optLong("wait_ms", 5_000)
        return withClient { client ->
            try {
                Picc.read(client, waitMs = waitMs) { target, channel ->
                    JSONObject()
                        .put("type", target.type)
                        .put("uid", target.uid.hex())
                        .put("atqa", target.atqa?.hex() ?: "")
                        .put("sak", target.sak ?: -1)
                        .put("ats", target.ats?.hex() ?: "")
                        .put("transcript", exchangeAll(channel, cmds))
                }
            } catch (e: ReaderException) {
                JSONObject().put("ok", false).put("error", e.problem.name.lowercase())
            }
        }
    }

    /**
     * Lab-only: sends an explicit list of POSIL commands in one POSIL session, for probing
     * card-reader technologies the shared allow-list does not cover (alternate PICC_DETECT
     * modes, FeliCa, VICC, MIFARE). Only card-reader ids are admitted; PED/PIN/key ids are
     * refused here and in [PosilClient.labRequest]. No app flow uses this.
     */
    private fun opProbe(o: JSONObject): JSONObject = withClient { client ->
        client.session {
            val steps = o.optJSONArray("steps") ?: JSONArray()
            val out = JSONArray()
            for (i in 0 until steps.length()) {
                val st = steps.getJSONObject(i)
                val cmd = st.getInt("cmd")
                val item = JSONObject().put("cmd", cmd)
                if (cmd !in PROBE_IDS) {
                    out.put(item.put("ok", false).put("error", "not on the probe list"))
                    continue
                }
                val step = parseProbeStep(st)
                if (step.error != null) {
                    out.put(item.put("ok", false).put("error", step.error))
                    continue
                }
                if (step.waitMs > 0) Thread.sleep(step.waitMs)
                val t0 = System.nanoTime()
                try {
                    val reply = client.labRequest(cmd, step.args, step.timeoutMs)
                    item.put("ok", reply.ok).put("error", reply.error).put("code", reply.body.code)
                    reply.body.data?.let { item.put("data", it.hex()) }
                    reply.body.ints?.let { item.put("ints", it.joinToString(",")) }
                } catch (e: Exception) {
                    item.put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
                }
                item.put("ms", (System.nanoTime() - t0) / 1_000_000)
                out.put(item)
            }
            JSONObject().put("ok", true).put("steps", out)
        }
    }

    private fun opMsr(o: JSONObject): JSONObject {
        val waitMs = o.optLong("wait_ms", 10_000)
        return withClient { client ->
            try {
                val s = Msr.read(client, waitMs = waitMs)
                JSONObject()
                    .put("masked", s.maskedNumber ?: "")
                    .put("leading", s.leadingDigits)
                    .put("digits", s.digitCount)
                    .put("luhn", s.luhnValid)
                    .put("t1", s.trackLengths[0])
                    .put("t2", s.trackLengths[1])
                    .put("t3", s.trackLengths[2])
                    .put("name_hidden", s.nameHidden)
                    .put("expiry_hidden", s.expiryHidden)
            } catch (e: ReaderException) {
                JSONObject().put("ok", false).put("error", e.problem.name.lowercase())
            }
        }
    }

    private fun renderText(text: String): ByteArray {
        val paint = TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 30f
            typeface = Typeface.MONOSPACE
        }
        val width = Printer.WIDTH - 16
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL).build()
        val height = layout.height + 24
        val bitmap = Bitmap.createBitmap(Printer.WIDTH, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        canvas.save()
        canvas.translate(8f, 12f)
        layout.draw(canvas)
        canvas.restore()
        val pixels = IntArray(Printer.WIDTH * height)
        bitmap.getPixels(pixels, 0, Printer.WIDTH, 0, 0, Printer.WIDTH, height)
        return Printer.pack(pixels, Printer.WIDTH, height)
    }

    private fun opPrint(o: JSONObject): JSONObject {
        val text = o.optString("text", "")
        require(text.isNotEmpty()) { "empty text" }
        val raster = renderText(text)
        return withClient { client ->
            try {
                val status = Printer.print(client, raster)
                JSONObject()
                    .put("name", status.name ?: "")
                    .put("width", status.width)
                    .put("temperature", status.temperature ?: -1)
                    .put("paper", status.paper ?: false)
            } catch (e: Printer.PrintException) {
                JSONObject().put("ok", false).put("error", e.problem.name.lowercase() + ": " + e.message)
            }
        }
    }
}
