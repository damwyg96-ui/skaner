package pl.magazyn.skaner

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Prosta atrapa komputera na lokalnym porcie: zapisuje, co dostała, i odpowiada według funkcji. */
private class FakePc(private val answer: (Int, String) -> String?) {
    val server = ServerSocket(0)
    val port: Int get() = server.localPort
    val received = CopyOnWriteArrayList<String>()

    @Volatile
    private var running = true

    init {
        Thread {
            var n = 0
            while (running) {
                try {
                    val s = server.accept()
                    s.soTimeout = 3000
                    val line = s.getInputStream().bufferedReader(Charsets.UTF_8).readLine() ?: ""
                    received.add(line)
                    n++
                    val reply = answer(n, line)
                    if (reply != null) {
                        s.getOutputStream().write((reply + "\n").toByteArray(Charsets.UTF_8))
                        s.getOutputStream().flush()
                    }
                    s.close()
                } catch (e: Exception) {
                    // zamknięcie serwera kończy pętlę
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        runCatching { server.close() }
    }
}

class ReceiverClientTest {
    private var pc: FakePc? = null
    private var client: ReceiverClient? = null

    @After
    fun tearDown() {
        pc?.stop()
        client?.shutdown()
    }

    private fun make(host: String = "127.0.0.1", answer: (Int, String) -> String?): ReceiverClient {
        val p = FakePc(answer)
        pc = p
        val c = ReceiverClient({ ReceiverClient.Config(host, p.port, "1234") }, { it.run() })
        c.connectTimeoutMs = 1000
        client = c
        return c
    }

    private fun call(c: ReceiverClient, cmd: String, payload: String = "", timeout: Int = 2000, retries: Int = 0, delay: Long = 20L): Reply {
        var result: Reply? = null
        val latch = CountDownLatch(1)
        c.request(cmd, payload, timeout, retries, delay) { r ->
            result = r
            latch.countDown()
        }
        assertTrue("brak odpowiedzi w czasie testu", latch.await(8, TimeUnit.SECONDS))
        return result!!
    }

    @Test
    fun wysyla_pin_polecenie_i_tresc_i_dzieli_odpowiedz_po_tabulatorach() {
        val c = make { _, _ -> "OK\tFOUND\tADD\tNAZWA\t25\tszt." }
        val r = call(c, "SCAN", "5900000000017")
        assertTrue(r.ok)
        assertEquals(listOf("OK", "FOUND", "ADD", "NAZWA", "25", "szt."), r.f)
        assertEquals("1234|SCAN|5900000000017", pc!!.received[0])
        assertTrue(r.isOk("FOUND"))
        assertFalse(r.isOk("DONE"))
    }

    @Test
    fun polecenia_ida_w_kolejnosci_wyslania() {
        val c = make { _, _ -> "OK\tPING" }
        val latch = CountDownLatch(5)
        val order = CopyOnWriteArrayList<String>()
        for (i in 1..5) {
            c.request("CMD$i", "", 2000) { order.add("CMD$i"); latch.countDown() }
        }
        assertTrue(latch.await(8, TimeUnit.SECONDS))
        assertEquals(listOf("CMD1", "CMD2", "CMD3", "CMD4", "CMD5"), order.toList())
        assertEquals(listOf("1234|CMD1|", "1234|CMD2|", "1234|CMD3|", "1234|CMD4|", "1234|CMD5|"), pc!!.received.toList())
    }

    @Test
    fun excel_zajety_jest_ponawiany_w_tym_samym_miejscu_kolejki() {
        // 1. odpowiedź na QTY: zajęty, 2.: zajęty, 3.: zapisane. Polecenie SCAN wysłane tuż po QTY musi poczekać na wynik QTY.
        val c = make { n, line ->
            when {
                line.contains("|QTY|") && n <= 2 -> "BUSY\tEXCEL"
                line.contains("|QTY|") -> "OK\tDONE\tDodano"
                else -> "OK\tFOUND"
            }
        }
        val latch = CountDownLatch(2)
        val retries = CopyOnWriteArrayList<Int>()
        val results = CopyOnWriteArrayList<String>()
        c.request("QTY", "3", 2000, 3, 20L, { retries.add(it) }) { r -> results.add("QTY:" + r.sub); latch.countDown() }
        c.request("SCAN", "5900000000017", 2000) { r -> results.add("SCAN:" + r.sub); latch.countDown() }
        assertTrue(latch.await(8, TimeUnit.SECONDS))
        assertEquals(listOf("1234|QTY|3", "1234|QTY|3", "1234|QTY|3", "1234|SCAN|5900000000017"), pc!!.received.toList())
        assertEquals(listOf(1, 2), retries.toList())
        assertEquals(listOf("QTY:DONE", "SCAN:FOUND"), results.toList())
    }

    @Test
    fun po_wyczerpaniu_ponowien_oddaje_BUSY() {
        val c = make { _, _ -> "BUSY\tEXCEL" }
        val r = call(c, "QTY", "3", retries = 2)
        assertEquals("BUSY", r.kind)
        assertEquals(3, pc!!.received.size)   // pierwsza próba + 2 ponowienia
    }

    @Test
    fun zajety_z_innego_powodu_nie_jest_ponawiany() {
        val c = make { _, _ -> "BUSY\tWAITING" }
        val r = call(c, "SCAN", "5900000000017", retries = 3)
        assertEquals("BUSY", r.kind)
        assertEquals(1, pc!!.received.size)
    }

    @Test
    fun brak_odpowiedzi_nie_jest_ponawiany_bo_operacja_mogla_sie_wykonac() {
        val c = make { _, _ -> null }      // komputer przyjmuje polecenie i milczy
        val r = call(c, "QTY", "3", timeout = 300, retries = 3)
        assertFalse(r.ok)
        assertEquals(1, pc!!.received.size)
        assertEquals(QtyOutcome.UNSURE, QtyReply.classify(r))
    }

    @Test
    fun brak_komputera_to_blad_polaczenia() {
        val c = make { _, _ -> "OK\tPING" }
        pc!!.stop()
        val r = call(c, "PING", timeout = 500)
        assertFalse(r.ok)
        assertTrue(r.error, r.error.startsWith("Brak połączenia z komputerem"))
    }

    @Test
    fun puste_ip_zwraca_blad_od_razu() {
        val c = make(host = "") { _, _ -> "OK\tPING" }
        val r = call(c, "PING")
        assertFalse(r.ok)
        assertEquals("Wpisz adres komputera w ustawieniach.", r.error)
        assertEquals(0, pc!!.received.size)
    }

    @Test
    fun mierzy_czasy_odpowiedzi_i_liczy_polecenia_w_kolejce() {
        val c = make { _, _ -> "OK\tPING" }
        val seen = CopyOnWriteArrayList<Int>()
        c.onQueueChanged = { seen.add(it) }
        call(c, "PING")
        call(c, "PING")
        assertEquals(2, c.stats.count("PING"))
        assertTrue(c.stats.summary(), c.stats.summary().startsWith("PING "))
        val end = System.currentTimeMillis() + 3000
        while (c.pending != 0 && System.currentTimeMillis() < end) Thread.sleep(10)   // licznik spada tuż po przekazaniu odpowiedzi
        assertEquals(0, c.pending)
        assertTrue(seen.toString(), seen.contains(1) && seen.last() == 0)
    }
}
