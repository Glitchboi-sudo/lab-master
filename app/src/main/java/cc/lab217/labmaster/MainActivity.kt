package cc.lab217.labmaster

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors

/**
 * Panel maestro para terminales de pago con root: proxy MITM, agente POSIL, frida-server y la
 * CA del sistema (elegible desde un archivo, instalada con rootd y activada con el proxy), más
 * dos modos: TODO LAB / TODO NORMAL. Los widgets del menú rápido (TileService) comparten los
 * mismos toggles a través de [Lab].
 */
class MainActivity : Activity() {
    private val bg = Color.parseColor("#0A0A0A")
    private val panel = Color.parseColor("#151515")
    private val textCol = Color.parseColor("#EFE6D6")
    private val muted = Color.parseColor("#948977")
    private val accent = Color.parseColor("#FF8A3C")

    private lateinit var content: LinearLayout
    private lateinit var logView: TextView
    private lateinit var caChosen: TextView
    private lateinit var caAction: Button
    private lateinit var samStatus: TextView
    private lateinit var samSlotIn: EditText
    private lateinit var samApduIn: EditText
    private val status = mutableMapOf<String, TextView>()
    private var state: LabState? = null
    private var fetching = false
    private val logLines = ArrayDeque<String>()
    private val exec = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 2_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(18), dp(18), dp(18), dp(24))
        }
        val scroll = ScrollView(this).apply { addView(content); setBackgroundColor(bg) }
        setContentView(scroll)
        // targetSdk 35 draws edge-to-edge: reserve the status and navigation bars (and cutout)
        // so the first card is not under the clock and the log is not under the nav buttons.
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(
                android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        buildUi()
        handler.post(tick)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ---------------------------------------------------------------------------------- helpers

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun label(s: String, size: Float, color: Int = textCol, bold: Boolean = false, mono: Boolean = false) =
        TextView(this).apply {
            text = s
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            setTextColor(color)
            typeface = if (mono) Typeface.MONOSPACE else if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            setPadding(0, dp(2), 0, dp(2))
        }

    private fun block(strokeColor: Int = muted): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 0f
            setColor(panel)
            setStroke(dp(1), strokeColor)
        }
        setPadding(dp(14), dp(12), dp(14), dp(14))
    }

    private fun action(text: String, primary: Boolean, onClick: () -> Unit): Button = Button(this).apply {
        this.text = text
        textSize = 13f
        isAllCaps = false
        stateListAnimator = null
        setTextColor(if (primary) bg else textCol)
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 0f
            setColor(if (primary) accent else panel)
            if (!primary) setStroke(dp(1), accent)
        }
        setPadding(dp(8), dp(10), dp(8), dp(10))
        setOnClickListener { onClick() }
    }

    private fun add(v: View, top: Int = 0, bottom: Int = 0) {
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(top)
        lp.bottomMargin = dp(bottom)
        content.addView(v, lp)
    }

    private fun row(vararg buttons: Button) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.forEachIndexed { i, b ->
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            if (i < buttons.size - 1) lp.rightMargin = dp(8)
            row.addView(b, lp)
        }
        content.addView(row, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })
    }

    private fun log(msg: String) {
        handler.post {
            logLines.addFirst("[%1\$tH:%1\$tM:%1\$tS] %2\$s".format(System.currentTimeMillis(), msg))
            while (logLines.size > 14) logLines.removeLast()
            logView.text = logLines.joinToString("\n")
        }
    }

    private fun ui(block: () -> Unit) = handler.post(block)

    // --------------------------------------------------------------------------------------- ui

    private fun buildUi() {
        add(label("LAB MASTER", 28f, accent, bold = true).apply { letterSpacing = 0.12f })
        add(label("TERMINALES DE PAGO · PANEL DE LABORATORIO · ROOT", 11f, muted, mono = true), bottom = 14)

        // Master modes
        val master = block(accent)
        master.addView(label("MODO DE OPERACIÓN", 11f, muted, mono = true))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val lab = action("TODO ON · LAB", true) { masterMode(true) }
        val normal = action("TODO OFF · NORMAL", false) { masterMode(false) }
        row.addView(lab, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
        row.addView(normal, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        master.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        master.addView(label("LAB: CA elegida + proxy + agente + frida.  NORMAL: apaga todo (CA off reinicia zygote).", 10f, muted), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        add(master, bottom = 14)

        // Status
        val st = block()
        st.addView(label("ESTADO", 11f, muted, mono = true))
        for (key in listOf("rootd", "proxy", "agent", "frida", "ca", "ca_chosen")) {
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            line.addView(label(nameOf(key), 13f), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val value = label("…", 11f, muted, mono = true).apply { gravity = android.view.Gravity.END }
            status[key] = value
            line.addView(value, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            st.addView(line, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(5) })
        }
        add(st, bottom = 14)

        // Individual toggles
        add(controlBlock("PROXY HTTP (MITM)",
            "settings global http_proxy → 127.0.0.1:8080 / :0",
            "TOGGLE PROXY") { toggle("proxy") }, bottom = 10)
        add(controlBlock("AGENTE POSIL",
            "servicio TCP en 127.0.0.1:9091 (adb forward tcp:9091 tcp:9091)",
            "TOGGLE AGENTE") { toggle("agent") }, bottom = 10)
        add(controlBlock("FRIDA SERVER",
            "frida-server en /data/local/tmp/lab (requiere rootd)",
            "TOGGLE FRIDA") { toggle("frida") }, bottom = 10)

        // System CA: pick a certificate, install it system-wide and enable the proxy for it.
        val ca = block()
        ca.addView(label("CA DEL SISTEMA + PROXY", 14f, textCol, bold = true))
        ca.addView(label("Elige un certificado PEM o DER. Se instala como CA de confianza del sistema (rootd: tmpfs + namespaces de zygote) y se enciende el proxy 127.0.0.1:8080 con esa CA.",
            10f, muted, mono = true).apply { setPadding(0, dp(4), 0, dp(6)) })
        caChosen = label("CA elegida: —", 12f, textCol, mono = true).apply { setPadding(0, dp(2), 0, dp(8)) }
        ca.addView(caChosen)
        caAction = action("ACTIVAR CA + PROXY", true) { toggleCa() }
        val pick = action("ELEGIR CERTIFICADO…", false) { pickCa() }
        val caRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        caRow.addView(pick, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
        caRow.addView(caAction, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        ca.addView(caRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        add(ca, bottom = 10)

        // SAM / PSAM sockets (slots 1..4): probe, ATR and raw APDU console.
        val sam = block()
        sam.addView(label("SAM / PSAM (slots 1..4)", 14f, textCol, bold = true))
        sam.addView(label("Detecta, abre (ATR) y envía APDUs crudas al socket SAM/PSAM. En esta unidad los slots 1 y 2 reportan tarjeta presente; ICC_OPEN devuelve 0xF7C4. Las APDUs van directo a la SAM: una escritura puede cambiar sus claves o su estado.", 10f, muted, mono = true).apply { setPadding(0, dp(4), 0, dp(6)) })
        samStatus = label("SAM: sin probar", 11f, textCol, mono = true)
        sam.addView(samStatus, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })
        val samInputs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun input(hint: String, text: String, weight: Float): EditText = EditText(this).apply {
            this.hint = hint
            setText(text)
            setTextColor(textCol)
            setHintTextColor(muted)
            setBackgroundColor(panel)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        samSlotIn = input("slot", "1", 1f).apply { inputType = InputType.TYPE_CLASS_NUMBER }
        samApduIn = input("APDU hex (varias separadas por espacio)", "", 4f)
        samInputs.addView(samSlotIn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
        samInputs.addView(samApduIn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 4f))
        sam.addView(samInputs, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
        val samRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val samProbe = action("PROBAR SAM 1..4", false) { probeSams() }
        val samSend = action("ENVIAR APDU", true) { sendSamApdu() }
        samRow.addView(samProbe, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
        samRow.addView(samSend, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        sam.addView(samRow)
        add(sam, bottom = 10)

        // Quick settings widgets
        val widgets = block()
        widgets.addView(label("WIDGETS DEL MENÚ RÁPIDO", 14f, textCol, bold = true))
        widgets.addView(label("Cinco toggles de un toque en el panel de ajustes rápidos: Lab Master, Proxy, Agente, Frida y CA sistema. Desliza dos dedos desde arriba → lápiz (editar) → arrastra el widget.",
            10f, muted, mono = true).apply { setPadding(0, dp(4), 0, dp(6)) })
        for ((title, name, icon) in listOf(
            Triple("AÑADIR · LAB MASTER", "Lab Master", "el interruptor maestro: LAB / NORMAL"),
            Triple("AÑADIR · PROXY", "Proxy", "el proxy HTTP 127.0.0.1:8080"),
            Triple("AÑADIR · AGENTE", "Agente", "el agente POSIL en 127.0.0.1:9091"),
            Triple("AÑADIR · FRIDA", "Frida", "frida-server (requiere rootd)"),
            Triple("AÑADIR · CA SISTEMA", "CA sistema", "instala la CA elegida y enciende el proxy"),
        )) {
            widgets.addView(action(title, false) { tileHelp(name, icon) }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })
        }
        add(widgets, bottom = 10)

        logView = label("", 11f, muted, mono = true)
        add(label("REGISTRO", 11f, muted, mono = true), bottom = 4)
        add(logView)
    }

    private fun nameOf(key: String) = when (key) {
        "rootd" -> "Daemon root (labrootd)"
        "proxy" -> "Proxy HTTP"
        "agent" -> "Agente POSIL :9091"
        "frida" -> "Frida server"
        "ca" -> "CA del sistema"
        "ca_chosen" -> "CA elegida"
        else -> key
    }

    private fun controlBlock(title: String, detail: String, buttonText: String, onClick: () -> Unit): LinearLayout =
        block().apply {
            addView(label(title, 14f, textCol, bold = true))
            addView(label(detail, 10f, muted, mono = true).apply { setPadding(0, dp(4), 0, dp(6)) })
            addView(action(buttonText, false, onClick), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }

    private fun tileHelp(name: String, what: String) {
        android.app.AlertDialog.Builder(this)
            .setTitle("Widget: $name")
            .setMessage("Es $what.\n\n1. Desliza dos dedos desde arriba para abrir Ajustes rápidos.\n2. Toca el lápiz (Editar).\n3. Desliza hasta «Widgets de la aplicación», mantén «$name» y arrástralo a la posición que quieras.")
            .setPositiveButton("OK", null)
            .show()
    }

    // ---------------------------------------------------------------------------------- state

    private fun refresh() {
        if (!fetching) {
            fetching = true
            exec.execute {
                val s = Lab.state(this)
                ui {
                    state = s
                    fetching = false
                    renderStatus(s)
                }
            }
        }
        state?.let { renderStatus(it) }
    }

    private fun renderStatus(s: LabState) {
        status["rootd"]?.let {
            it.text = if (s.rootd) "ok (rootd :${Lab.ROOTD_PORT})" else "sin daemon (labrootd)"
            it.setTextColor(if (s.rootd) textCol else accent)
        }
        status["proxy"]?.let {
            it.text = if (s.proxyOn) Lab.PROXY else "off"
            it.setTextColor(if (s.proxyOn) accent else muted)
        }
        status["agent"]?.let {
            it.text = if (s.agentOn) "activo :${AgentService.PORT}" else "apagado"
            it.setTextColor(if (s.agentOn) accent else muted)
        }
        status["frida"]?.let {
            it.text = when {
                s.fridaPid > 0 -> "pid ${s.fridaPid}"
                !s.rootd -> "?"
                else -> "detenido"
            }
            it.setTextColor(if (s.fridaPid > 0) accent else muted)
        }
        status["ca"]?.let {
            it.text = when {
                s.ca -> "activo (${s.caCount} certs)"
                !s.rootd -> "?"
                else -> "inactivo (fábrica)"
            }
            it.setTextColor(if (s.ca) accent else muted)
        }
        status["ca_chosen"]?.let {
            it.text = s.caLabel.ifBlank { s.caName }.ifBlank { if (s.certs > 0) "del daemon (${s.certs})" else "ninguna" }
        }
        caChosen.text = "CA elegida: " + s.caLabel.ifBlank { s.caName }.ifBlank { if (s.certs > 0) "las del daemon (${s.certs})" else "—" }
        caAction.text = if (s.ca) "DESACTIVAR CA (Y PROXY)" else "ACTIVAR CA + PROXY"
    }

    // --------------------------------------------------------------------------------- actions

    private fun toggle(key: String) {
        exec.execute {
            val result = runCatching { Lab.toggle(this, key) }.getOrElse { "error: ${it.message}" }
            log(result)
            ui { refresh() }
        }
    }

    private fun toggleCa() {
        val active = state?.ca == true
        exec.execute {
            val result = if (active) Lab.caOff(this) else Lab.caOn(this)
            log(result.message)
            ui { refresh() }
        }
    }

    private fun masterMode(on: Boolean) {
        log(if (on) "modo LAB: encendiendo todo…" else "modo NORMAL: apagando todo…")
        exec.execute {
            val lines = if (on) Lab.masterOn(this) else Lab.masterOff(this)
            lines.forEach { log(it) }
            ui { refresh() }
        }
    }

    private fun probeSams() {
        log("SAM: probando slots 1..4…")
        exec.execute {
            val text = try {
                Sam.probeAll().joinToString("\n") { s -> "slot ${s.n}: ${s.note}" }
            } catch (e: Exception) {
                "SAM: error ${e.message ?: e.javaClass.simpleName}"
            }
            ui { samStatus.text = text }
            log(text.lineSequence().firstOrNull() ?: "SAM: sin resultado")
        }
    }

    private fun sendSamApdu() {
        val slot = samSlotIn.text.toString().trim().toIntOrNull() ?: 1
        val cmds = samApduIn.text.toString().split(' ', ',', ';').map { it.trim() }.filter { it.isNotEmpty() }
        if (cmds.isEmpty()) {
            log("SAM: escribe una APDU en hex")
            return
        }
        log("SAM $slot: ${cmds.size} APDU…")
        exec.execute {
            val text = try {
                val r = Sam.transact(slot, cmds)
                val sb = StringBuilder()
                if (r.atr.isNotEmpty()) sb.append("ATR ").append(r.atr).append("\n")
                for (l in r.lines) sb.append(l.req).append("  →  ").append(l.rsp).append("\n")
                if (r.error != null) sb.append("error: ").append(r.error)
                sb.toString().trim()
            } catch (e: Exception) {
                "SAM: error ${e.message ?: e.javaClass.simpleName}"
            }
            ui { samStatus.text = text }
            log("SAM $slot: " + (text.lineSequence().firstOrNull() ?: "sin resultado"))
        }
    }

    private fun pickCa() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, REQ_CA)
    }

    @Deprecated("Activity result API without AndroidX")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CA || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        exec.execute {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalArgumentException("no se pudo abrir el archivo")
                if (bytes.size > 131_072) throw IllegalArgumentException("archivo demasiado grande")
                val cert = Lab.chooseCa(this, bytes)
                log("CA elegida: ${cert.label} → ${cert.fileName}")
                if (state?.ca == true) {
                    val r = Lab.caOn(this)
                    log("reinstalando: ${r.message}")
                } else {
                    log("pulsa ACTIVAR CA + PROXY para instalarla en el sistema")
                }
            } catch (e: Exception) {
                log("CA: ${e.message ?: e.javaClass.simpleName}")
            }
            ui { refresh() }
        }
    }

    companion object {
        private const val REQ_CA = 41
    }
}
