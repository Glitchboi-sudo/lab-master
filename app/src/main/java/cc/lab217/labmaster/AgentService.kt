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
                "screen" -> opScreen(o.optBoolean("on", true))
                "icc" -> opIcc(o)
                "picc" -> opPicc(o)
                "msr" -> opMsr(o)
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

    private fun opScreen(on: Boolean): JSONObject = withClient { client ->
        val reply = client.request(Posil.SCREEN_STATE, ParcelOut().ints(if (on) 1 else 0).toByteArray(), 3_000)
        JSONObject().put("ok", reply.ok).put("error", reply.error).put("code", reply.body.code)
    }

    private fun hexToBytes(text: String): ByteArray {
        val clean = text.filter { it.isLetterOrDigit() }
        require(clean.length % 2 == 0) { "odd hex length" }
        return ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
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
        return withClient { client ->
            val res = Icc.readIfPresent(client, allowPinVerify = allowPin) { atr, channel ->
                JSONObject().put("atr", atr.hex()).put("transcript", exchangeAll(channel, cmds))
            }
            res ?: JSONObject().put("ok", false).put("error", "no_card")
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
