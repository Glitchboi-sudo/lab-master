package cc.lab217.labmaster

import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import java.util.concurrent.Executors

/**
 * Base for the quick-settings tiles: each tile reads live state from [Lab] on a worker thread
 * (rootd is a TCP socket; the main thread must stay free) and paints itself when it answers.
 */
abstract class LabTile : TileService() {
    abstract val key: String
    abstract val title: String

    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    override fun onStartListening() = refresh()
    override fun onTileAdded() = refresh()

    override fun onClick() {
        worker.execute {
            runCatching { Lab.toggle(applicationContext, key) }
            val s = runCatching { Lab.state(applicationContext) }.getOrNull()
            main.post {
                if (s != null) paint(s)
                qsTile?.updateTile()
            }
        }
    }

    private fun refresh() {
        worker.execute {
            val s = runCatching { Lab.state(applicationContext) }.getOrNull() ?: return@execute
            main.post {
                paint(s)
                qsTile?.updateTile()
            }
        }
    }

    private fun paint(s: LabState) {
        val tile = qsTile ?: return
        val (active, subtitle) = status(s)
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = title
        tile.subtitle = subtitle.take(36)
    }

    abstract fun status(s: LabState): Pair<Boolean, String>
}

/** Master switch: anything on counts as LAB; one tap turns the whole lab on or off. */
class MasterTile : LabTile() {
    override val key = "master"
    override val title = "Lab Master"
    override fun status(s: LabState): Pair<Boolean, String> {
        val active = s.proxyOn || s.ca || s.fridaPid > 0 || s.agentOn
        return active to if (active) "LAB" else "NORMAL"
    }
}

class ProxyTile : LabTile() {
    override val key = "proxy"
    override val title = "Proxy"
    override fun status(s: LabState): Pair<Boolean, String> =
        s.proxyOn to if (s.proxyOn) "127.0.0.1:8080" else "off"
}

class AgentTile : LabTile() {
    override val key = "agent"
    override val title = "Agente"
    override fun status(s: LabState): Pair<Boolean, String> =
        s.agentOn to if (s.agentOn) ":${AgentService.PORT}" else "off"
}

class FridaTile : LabTile() {
    override val key = "frida"
    override val title = "Frida"
    override fun status(s: LabState): Pair<Boolean, String> =
        (s.fridaPid > 0) to if (s.fridaPid > 0) "pid ${s.fridaPid}" else "off"
}

class CaTile : LabTile() {
    override val key = "ca"
    override val title = "CA sistema"
    override fun status(s: LabState): Pair<Boolean, String> {
        val name = s.caLabel.ifBlank { s.caName }.ifBlank { s.certs.toString() }
        return s.ca to if (s.ca) name else if (s.caName.isBlank() && s.certs == 0) "elige CA" else "off"
    }
}
