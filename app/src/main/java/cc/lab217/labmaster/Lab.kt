package cc.lab217.labmaster

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Base64
import java.io.File
import java.net.Socket

/** One snapshot of the lab so the panel and the quick-settings tiles agree. */
data class LabState(
    val rootd: Boolean,
    val ca: Boolean,
    val caCount: Int,
    val certs: Int,
    val fridaPid: Int,
    val proxyOn: Boolean,
    val agentOn: Boolean,
    val caName: String,
    val caLabel: String,
)

/**
 * Every switch Lab Master owns. The activity and the quick-settings tiles both call this object,
 * so a toggle behaves the same from either place. Blocking calls (rootd socket, POSIL) must run
 * on a worker thread, never on the main one.
 */
object Lab {
    const val ROOTD_PORT = 9092
    const val PROXY = "127.0.0.1:8080"
    const val PROXY_OFF = ":0"
    private const val PREFS = "labmaster"
    private const val KEY_CA_NAME = "ca_name"
    private const val KEY_CA_LABEL = "ca_label"

    data class Result(val ok: Boolean, val message: String)

    fun rootd(command: String, timeoutMs: Int = 3_000): String = try {
        Socket("127.0.0.1", ROOTD_PORT).use { s ->
            s.soTimeout = timeoutMs
            s.getOutputStream().write((command + "\n").toByteArray(Charsets.UTF_8))
            s.getOutputStream().flush()
            s.getInputStream().bufferedReader(Charsets.UTF_8).readLine() ?: ""
        }
    } catch (_: Exception) {
        ""
    }

    private fun number(pattern: String, text: String): Int =
        Regex(pattern).find(text)?.groupValues?.get(1)?.toIntOrNull() ?: -1

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun proxyOn(ctx: Context): Boolean =
        (Settings.Global.getString(ctx.contentResolver, "http_proxy") ?: "").startsWith("127.0.0.1:")

    fun setProxy(ctx: Context, on: Boolean): Boolean = try {
        Settings.Global.putString(ctx.contentResolver, "http_proxy", if (on) PROXY else PROXY_OFF)
    } catch (_: SecurityException) {
        false
    }

    fun state(ctx: Context): LabState {
        val st = rootd("status", 800)
        return LabState(
            rootd = st.isNotEmpty(),
            ca = number("ca=(\\d)", st) == 1,
            caCount = number("count=(\\d+)", st).coerceAtLeast(0),
            certs = number("certs=(\\d+)", st).coerceAtLeast(0),
            fridaPid = number("frida=(\\d+)", st).coerceAtLeast(0),
            proxyOn = proxyOn(ctx),
            agentOn = AgentService.running,
            caName = prefs(ctx).getString(KEY_CA_NAME, "") ?: "",
            caLabel = prefs(ctx).getString(KEY_CA_LABEL, "") ?: "",
        )
    }

    // --------------------------------------------------------------------------------------------- CA

    private fun caFile(ctx: Context) = File(ctx.filesDir, "ca.pem")

    /** Validates a picked certificate, remembers it in the app and returns its system file name. */
    fun chooseCa(ctx: Context, bytes: ByteArray): CaCert.Parsed {
        val parsed = CaCert.parse(bytes)
        caFile(ctx).writeText(parsed.pem)
        prefs(ctx).edit().putString(KEY_CA_NAME, parsed.fileName).putString(KEY_CA_LABEL, parsed.label).apply()
        return parsed
    }

    /**
     * Installs the chosen CA system-wide and turns the HTTP proxy on for it.
     * Falls back to the certificates the daemon already holds when the app has none chosen yet.
     */
    fun caOn(ctx: Context): Result {
        if (rootd("ping", 800) != "pong") return Result(false, "sin rootd (labrootd no responde en :$ROOTD_PORT)")
        val file = caFile(ctx)
        val name = prefs(ctx).getString(KEY_CA_NAME, "") ?: ""
        if (file.isFile && name.isNotEmpty()) {
            rootd("ca clear", 1_500)
            val b64 = Base64.encodeToString(file.readText().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val added = rootd("ca add $name $b64", 8_000)
            if (!added.startsWith("ok")) return Result(false, "ca add: ${added.ifEmpty { "sin respuesta" }}")
        } else if (rootd("ca list", 1_500).substringAfter("list=").isBlank()) {
            return Result(false, "sin CA elegida (usa ELEGIR CERTIFICADO…)")
        }
        val on = rootd("ca on", 60_000)
        if (!on.startsWith("ok")) return Result(false, "ca on: ${on.ifEmpty { "sin respuesta" }}")
        val proxyOk = setProxy(ctx, true)
        val label = prefs(ctx).getString(KEY_CA_LABEL, "").orEmpty().ifBlank { name.ifBlank { "del daemon" } }
        return Result(true, "CA \"$label\" instalada (${state(ctx).caCount} certs) · proxy ${if (proxyOk) "ON" else "OFF, falta WRITE_SECURE_SETTINGS"}")
    }

    fun caOff(ctx: Context): Result {
        val proxy = setProxy(ctx, false)
        val reply = rootd("ca off", 30_000)
        return if (reply.startsWith("ok")) {
            Result(true, "CA OFF · proxy ${if (proxy) "OFF" else "sin permiso"} · zygote reiniciado")
        } else {
            Result(false, "sin rootd (la CA sigue instalada hasta reiniciar)")
        }
    }

    // ------------------------------------------------------------------------------------ master mode

    fun masterOn(ctx: Context): List<String> {
        val logs = ArrayList<String>()
        logs.add(if (setProxy(ctx, true)) "proxy ON ($PROXY)" else "proxy: falta WRITE_SECURE_SETTINGS")
        ctx.startForegroundService(Intent(ctx, AgentService::class.java))
        logs.add("agente iniciado :${AgentService.PORT}")
        val ca = caOn(ctx)
        logs.add("CA: ${ca.message}")
        val f = rootd("frida on", 15_000)
        logs.add("frida: ${f.ifEmpty { "sin rootd" }}")
        return logs
    }

    fun masterOff(ctx: Context): List<String> {
        val logs = ArrayList<String>()
        if (AgentService.running) {
            ctx.stopService(Intent(ctx, AgentService::class.java))
            logs.add("agente detenido")
        }
        logs.add(if (setProxy(ctx, false)) "proxy OFF ($PROXY_OFF)" else "proxy: falta WRITE_SECURE_SETTINGS")
        val f = rootd("frida off", 15_000)
        if (f.isNotEmpty()) logs.add("frida: $f")
        val ca = rootd("ca off", 30_000)
        logs.add("CA: ${ca.ifEmpty { "sin rootd (sigue activa hasta reiniciar)" }}")
        return logs
    }

    // ---------------------------------------------------------------------------------------- tiles

    fun toggleAgent(ctx: Context): String = if (AgentService.running) {
        ctx.stopService(Intent(ctx, AgentService::class.java))
        "agente detenido"
    } else {
        ctx.startForegroundService(Intent(ctx, AgentService::class.java))
        "agente iniciado (127.0.0.1:${AgentService.PORT})"
    }

    /** One-tap action for a quick-settings tile. Returns what happened for the log. */
    fun toggle(ctx: Context, key: String): String = when (key) {
        "master" -> {
            val s = state(ctx)
            val active = s.proxyOn || s.ca || s.fridaPid > 0 || s.agentOn
            if (active) masterOff(ctx).joinToString(" · ") else masterOn(ctx).joinToString(" · ")
        }
        "proxy" -> {
            val on = !proxyOn(ctx)
            val ok = setProxy(ctx, on)
            if (!ok) "proxy: falta WRITE_SECURE_SETTINGS" else if (on) "proxy ON ($PROXY)" else "proxy OFF ($PROXY_OFF)"
        }
        "agent" -> toggleAgent(ctx)
        "frida" -> {
            val pid = number("frida=(\\d+)", rootd("status", 800))
            val answer = rootd(if (pid > 0) "frida off" else "frida on", 15_000)
            "frida: ${answer.ifEmpty { "sin rootd" }}"
        }
        "ca" -> {
            val s = state(ctx)
            (if (s.ca) caOff(ctx) else caOn(ctx)).message
        }
        else -> "?"
    }
}
