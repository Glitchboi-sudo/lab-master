package cc.iwakura.total3.posil

import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random

/** Why a POSIL exchange failed, in terms a screen can explain. */
class PosilException(val reason: Reason, message: String) : IOException(message) {
    enum class Reason {
        /** The relay closed the connection before greeting us: not allowed, or busy with another client. */
        REJECTED,
        /** The secure processor did not become ready in time. */
        NOT_READY,
        /** No reply within the timeout. */
        TIMEOUT,
        /** The connection dropped. */
        DISCONNECTED,
        /** This module refuses to send the request. */
        REFUSED,
    }
}

/**
 * One POSIL session over an already connected stream pair (on the device: a `LocalSocket` to the
 * reserved socket `posrelay`). A reader thread matches replies to requests by serial and keeps
 * the secure processor's state. Blocking calls: never use it from the main thread.
 *
 * The relay serves one client at a time, so hold a client only while a reader or the printer is
 * in use and [close] it afterwards.
 */
class PosilClient(input: InputStream, private val output: OutputStream) : Closeable {
    data class Reply(val error: Int, val body: Posil.Body) {
        /** The daemon ran the request and, for replies that carry one, the status word is 0. */
        val ok get() = error == 0 && (!body.general || body.code == 0)
    }

    private class Pending(val cmd: Int) {
        val done = CountDownLatch(1)
        @Volatile var reply: Reply? = null
    }

    private val input = DataInputStream(input)
    private val pending = ConcurrentHashMap<Int, Pending>()
    private val greeted = CountDownLatch(1)
    private val stateLock = Object()
    @Volatile private var spState = -1
    @Volatile private var closed = false
    @Volatile private var failure: String? = null
    private var keepalive: Thread? = null

    /**
     * Track data of swipe events (4129) received while [collectSwipes] is set. Whoever takes an
     * array out must zero it. Events that arrive outside a magstripe session are wiped unseen.
     */
    val swipes = LinkedBlockingQueue<ByteArray>()
    @Volatile var collectSwipes = false

    /** Status words of the print result events (4146) received so far, in order. */
    val printResults = LinkedBlockingQueue<Int>()

    private val reader = thread(name = "posil-reader", isDaemon = true) { readLoop() }

    private fun readLoop() {
        try {
            while (true) {
                val length = input.readInt() // big-endian
                if (length !in 4..Posil.MAX_FRAME) throw IOException("frame length $length")
                val payload = ByteArray(length)
                input.readFully(payload)
                val message = Posil.decode(payload) { pending[it]?.cmd }
                payload.fill(0) // a card's answer may hold cardholder data; decode copied what it needs
                when (message) {
                    is Posil.Message.Reply -> pending.remove(message.serial)?.let {
                        it.reply = Reply(message.error, message.body)
                        it.done.countDown()
                    }
                    is Posil.Message.Event -> onEvent(message)
                }
            }
        } catch (e: IOException) {
            failure = if (e is EOFException) "connection closed" else (e.message ?: "I/O error")
        } finally {
            closed = true
            greeted.countDown()
            synchronized(stateLock) { stateLock.notifyAll() }
            pending.values.forEach { it.done.countDown() }
        }
    }

    private fun onEvent(event: Posil.Message.Event) {
        when (event.id) {
            Posil.EVENT_CONNECTED -> greeted.countDown()
            Posil.EVENT_SP_STATE -> synchronized(stateLock) {
                spState = event.body.state
                stateLock.notifyAll()
            }
            Posil.EVENT_SWIPE -> event.body.data?.let { data ->
                // An event without a status word (-1) also counts as a candidate swipe.
                if (collectSwipes && (event.body.code == 0 || event.body.code == -1)) swipes.add(data) else data.fill(0)
            }
            Posil.EVENT_PRINT_RESULT -> printResults.add(event.body.code)
            // A command refused because PIN entry is active; for a print chunk it ends the job.
            Posil.EVENT_FAILED_IN_PIN -> if (event.body.spCommand == Posil.PRINTER_PRINT) printResults.add(-1)
        }
    }

    /**
     * Waits for the greeting and for the secure processor to be ready, then tells it the screen
     * is on. Call once after connecting.
     */
    fun start(greetingTimeoutMs: Long = 5_000, readyTimeoutMs: Long = 10_000) {
        if (!greeted.await(greetingTimeoutMs, TimeUnit.MILLISECONDS)) {
            throw PosilException(PosilException.Reason.TIMEOUT, "no greeting from the relay")
        }
        if (closed) throw PosilException(PosilException.Reason.REJECTED, "the relay closed the connection before greeting")
        val deadline = System.nanoTime() + readyTimeoutMs * 1_000_000
        var poweredOn = false
        synchronized(stateLock) {
            while (spState != Posil.SP_READY && spState != 4 && !closed) {
                if (spState == Posil.SP_OFF && !poweredOn) {
                    poweredOn = true
                    send(Posil.SP_POWER, ParcelOut().ints(1).toByteArray())
                }
                val left = (deadline - System.nanoTime()) / 1_000_000
                if (left <= 0) throw PosilException(PosilException.Reason.NOT_READY, "secure processor state $spState")
                stateLock.wait(left)
            }
        }
        if (closed) throw PosilException(PosilException.Reason.DISCONNECTED, failure ?: "connection closed")
        request(Posil.SCREEN_STATE, ParcelOut().ints(1).toByteArray(), 3_000)
    }

    /**
     * Lab-only escape hatch for POSIL ids outside the shared allow-list (card-reader probing for
     * technologies the shipped app does not cover: FeliCa, VICC, MIFARE, alternate DETECT modes).
     * The caller enforces which ids are admitted; PED/PIN/key ids never are. Never use this from a
     * card-reading flow that could touch a card.
     */
    fun labRequest(cmd: Int, args: ByteArray = ByteArray(0), timeoutMs: Long = 5_000): Reply {
        if (cmd in PED_IDS) throw PosilException(PosilException.Reason.REFUSED, "command $cmd is PED/PIN/key")
        if (closed) throw PosilException(PosilException.Reason.DISCONNECTED, failure ?: "connection closed")
        val (serial, waiting) = send(cmd, args)
        val arrived = waiting.done.await(timeoutMs, TimeUnit.MILLISECONDS)
        waiting.reply?.let { return it }
        pending.remove(serial)
        if (!arrived) throw PosilException(PosilException.Reason.TIMEOUT, "no reply to command $cmd in $timeoutMs ms")
        throw PosilException(PosilException.Reason.DISCONNECTED, failure ?: "connection closed")
    }

    /** Sends one request and waits for its reply. */
    fun request(cmd: Int, args: ByteArray = ByteArray(0), timeoutMs: Long = 5_000): Reply {
        Posil.refusal(cmd, args)?.let { throw PosilException(PosilException.Reason.REFUSED, it) }
        if (closed) throw PosilException(PosilException.Reason.DISCONNECTED, failure ?: "connection closed")
        val (serial, waiting) = send(cmd, args)
        val arrived = waiting.done.await(timeoutMs, TimeUnit.MILLISECONDS)
        waiting.reply?.let { return it }
        pending.remove(serial)
        if (!arrived) throw PosilException(PosilException.Reason.TIMEOUT, "no reply to command $cmd in $timeoutMs ms")
        throw PosilException(PosilException.Reason.DISCONNECTED, failure ?: "connection closed")
    }

    private fun send(cmd: Int, args: ByteArray): Pair<Int, Pending> {
        val serial = nextSerial()
        val waiting = Pending(cmd)
        pending[serial] = waiting
        try {
            synchronized(output) {
                output.write(Posil.frame(cmd, serial, args))
                output.flush()
            }
        } catch (e: IOException) {
            pending.remove(serial)
            throw PosilException(PosilException.Reason.DISCONNECTED, e.message ?: "write failed")
        }
        return serial to waiting
    }

    /**
     * Runs [block] with the keepalive the daemon needs while a reader or a print job is open:
     * `SCREEN_STATE [1,1]` now and every 20 seconds, or the secure processor goes to sleep.
     */
    fun <T> session(keepaliveMs: Long = 20_000, block: () -> T): T {
        val screenOn = ParcelOut().ints(1).toByteArray()
        request(Posil.SCREEN_STATE, screenOn, 3_000)
        val beat = thread(name = "posil-keepalive", isDaemon = true) {
            try {
                while (true) {
                    Thread.sleep(keepaliveMs)
                    request(Posil.SCREEN_STATE, screenOn, 3_000)
                }
            } catch (_: InterruptedException) {
            } catch (_: IOException) {
            }
        }
        keepalive = beat
        try {
            return block()
        } finally {
            beat.interrupt()
        }
    }

    override fun close() {
        closed = true
        keepalive?.interrupt()
        runCatching { input.close() }
        runCatching { output.close() }
    }

    internal companion object {
        /** PED / PIN / key / emulation ids: never sent by [labRequest]. */
        val PED_IDS = setOf(
            63, 86, 128, 129, 130, 131, 132, 133, 134, 135, 136, 137, 138, 139, 140, 141, 142, 143,
            144, 145, 146, 147, 148, 149, 151, 152, 155, 157, 241, 65528, 65529, 65530, 65531, 65533,
            65534, 65535,
        )

        /** Process-wide, random 30-bit start, never reused; the relay reserves 0x7F000000..0x7F00FFFF. */
        val serials = AtomicInteger(Random.nextInt(1, 1 shl 30))

        fun nextSerial(): Int {
            while (true) {
                val serial = serials.getAndIncrement() and 0x3FFFFFFF
                if (serial != 0) return serial
            }
        }
    }
}
