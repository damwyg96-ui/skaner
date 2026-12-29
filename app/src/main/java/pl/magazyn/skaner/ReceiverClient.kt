package pl.magazyn.skaner

import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Czas odpowiedzi komputera na poszczególne polecenia (średnia z ostatnich [window] odpowiedzi).
 * Pokazuje w ustawieniach, czy wolny jest Excel (SCAN/QTY), czy sieć (PING) - bez zaglądania w okno odbiornika.
 */
class LatencyStats(private val window: Int = 20) {
    private val data = LinkedHashMap<String, ArrayList<Long>>()

    @Synchronized
    fun add(cmd: String, ms: Long) {
        val l = data.getOrPut(cmd) { ArrayList() }
        l.add(ms)
        while (l.size > window) l.removeAt(0)
    }

    @Synchronized
    fun average(cmd: String): Long? {
        val l = data[cmd] ?: return null
        if (l.isEmpty()) return null
        return l.sum() / l.size
    }

    @Synchronized
    fun count(cmd: String): Int = data[cmd]?.size ?: 0

    /** Np. "SCAN 210 ms (z 12) · QTY 340 ms (z 9) · PING 80 ms (z 30)"; pusty tekst, gdy nic jeszcze nie zmierzono. */
    @Synchronized
    fun summary(): String {
        val order = listOf("SCAN", "QTY", "SELECT", "MODE", "PING", "LISTALL")
        val parts = ArrayList<String>()
        for (cmd in order) {
            val l = data[cmd] ?: continue
            if (l.isEmpty()) continue
            parts.add("$cmd ${l.sum() / l.size} ms (z ${l.size})")
        }
        return parts.joinToString("  ·  ")
    }
}

/**
 * Połączenie z odbiornikiem na komputerze. Wszystkie polecenia idą jednym torem, w kolejności wysłania
 * (odbiornik i tak obsługuje jedno polecenie naraz, a kolejność SCAN -> QTY musi być zachowana).
 *
 * Nie zależy od Androida: odpowiedzi przekazuje funkcją [post] (w aplikacji - na wątek interfejsu).
 */
class ReceiverClient(
    private val config: () -> Config,
    private val post: (Runnable) -> Unit,
    val stats: LatencyStats = LatencyStats()
) {
    data class Config(val host: String, val port: Int, val pin: String)

    @Volatile
    var connectTimeoutMs: Int = 2500

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "odbiornik-polaczenie").also { it.isDaemon = true }
    }
    private val inFlight = AtomicInteger(0)

    /** Wołane na wątku interfejsu, gdy zmieni się liczba poleceń czekających lub wykonywanych. */
    @Volatile
    var onQueueChanged: ((Int) -> Unit)? = null

    val pending: Int get() = inFlight.get()

    /**
     * Wysyła polecenie [cmd] z treścią [payload]. [done] dostaje odpowiedź na wątku interfejsu.
     *
     * [busyRetries]: ile razy ponowić, gdy komputer odpowie "BUSY EXCEL" (Excel zajęty, polecenie NIE zostało wykonane).
     * Ponawianie dzieje się w tym samym miejscu kolejki, więc nic nie wskoczy przed ponowioną operację.
     * Brak odpowiedzi (przekroczony czas, zerwane połączenie) NIGDY nie jest ponawiany - operacja mogła się wykonać.
     */
    fun request(
        cmd: String,
        payload: String,
        readTimeoutMs: Int,
        busyRetries: Int = 0,
        busyDelayMs: Long = 700L,
        onRetry: ((Int) -> Unit)? = null,
        done: (Reply) -> Unit
    ) {
        val c = config()
        if (c.host.isEmpty()) {
            done(Reply(false, emptyList(), "Wpisz adres komputera w ustawieniach."))
            return
        }
        changeQueue(+1)
        executor.execute {
            var reply = attempt(c, cmd, payload, readTimeoutMs)
            var n = 0
            while (n < busyRetries && reply.ok && reply.kind == "BUSY" && reply.sub == "EXCEL") {
                n++
                val attemptNo = n
                if (onRetry != null) post(Runnable { onRetry(attemptNo) })
                try {
                    Thread.sleep(busyDelayMs)
                } catch (e: InterruptedException) {
                    break
                }
                reply = attempt(c, cmd, payload, readTimeoutMs)
            }
            val result = reply
            post(Runnable {
                try {
                    done(result)
                } finally {
                    changeQueue(-1)
                }
            })
        }
    }

    private fun changeQueue(delta: Int) {
        val n = inFlight.addAndGet(delta)
        onQueueChanged?.invoke(n)
    }

    private fun attempt(c: Config, cmd: String, payload: String, readTimeoutMs: Int): Reply {
        val t0 = System.nanoTime()
        val reply: Reply = try {
            Socket().use { socket ->
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(c.host, c.port), connectTimeoutMs)
                socket.soTimeout = readTimeoutMs
                val out = socket.getOutputStream()
                out.write("${c.pin}|$cmd|$payload\n".toByteArray(Charsets.UTF_8))
                out.flush()
                val line = socket.getInputStream().bufferedReader(Charsets.UTF_8).readLine()
                if (line == null) {
                    Reply(false, emptyList(), "Komputer zamknął połączenie bez odpowiedzi.")
                } else {
                    Reply(true, line.split("\t"), "")
                }
            }
        } catch (e: SocketTimeoutException) {
            Reply(false, emptyList(), "Komputer nie odpowiedział na czas. Sprawdź ekran Excela, może czeka tam okno dialogowe.")
        } catch (e: Exception) {
            Reply(false, emptyList(), "Brak połączenia z komputerem (${e.message}). Sprawdź IP, Wi-Fi i czy odbiornik działa.")
        }
        if (reply.ok) stats.add(cmd, (System.nanoTime() - t0) / 1_000_000L)
        return reply
    }

    fun shutdown() {
        executor.shutdownNow()
    }
}
