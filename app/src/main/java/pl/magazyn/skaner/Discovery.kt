package pl.magazyn.skaner

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Wykrywanie komputera z odbiornikiem w sieci Wi-Fi (bez wpisywania adresu IP).
 *
 * Telefon rozsyła krótkie zapytanie UDP "SKANER?" (broadcast, port 5598). Odbiornik odpowiada
 * wiadomością "SKANER!<TAB>nazwa komputera<TAB>port<TAB>wersja protokołu". Adres IP komputera
 * to adres, z którego przyszła odpowiedź.
 */
object Discovery {
    const val PORT = 5598

    data class Found(val ip: String, val name: String, val port: Int)

    /** Tylko do testów: zamiast rozgłaszania wysyłaj na te adresy (np. 127.0.0.1). */
    @Volatile
    var targetsOverride: List<InetAddress>? = null

    /** Adresy rozgłoszeniowe wszystkich aktywnych sieci telefonu + ogólny 255.255.255.255. */
    fun broadcastTargets(): List<InetAddress> {
        targetsOverride?.let { return it }
        val list = LinkedHashSet<InetAddress>()
        runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { ni ->
                if (ni.isUp && !ni.isLoopback) {
                    ni.interfaceAddresses.forEach { ia -> ia.broadcast?.let { list.add(it) } }
                }
            }
        }
        runCatching { list.add(InetAddress.getByName("255.255.255.255")) }
        return list.toList()
    }

    /** Wysyła zapytanie kilka razy i przez [totalMs] zbiera odpowiedzi. Wywoływać poza wątkiem głównym. */
    fun find(targets: List<InetAddress>, totalMs: Int = 2600, port: Int = PORT): List<Found> {
        val found = LinkedHashMap<String, Found>()
        val msg = "SKANER?".toByteArray(Charsets.UTF_8)
        val sendAt = longArrayOf(0L, 800L, 1600L)
        var sent = 0
        val buf = ByteArray(512)
        val start = System.currentTimeMillis()
        DatagramSocket().use { sock ->
            sock.broadcast = true
            sock.soTimeout = 200
            while (System.currentTimeMillis() - start < totalMs) {
                val elapsed = System.currentTimeMillis() - start
                if (sent < sendAt.size && elapsed >= sendAt[sent]) {
                    for (t in targets) {
                        runCatching { sock.send(DatagramPacket(msg, msg.size, t, port)) }
                    }
                    sent++
                }
                try {
                    val p = DatagramPacket(buf, buf.size)
                    sock.receive(p)
                    val f = String(p.data, 0, p.length, Charsets.UTF_8).trim().split("\t")
                    if (f.getOrNull(0) == "SKANER!") {
                        val ip = p.address.hostAddress ?: continue
                        val name = f.getOrNull(1)?.takeIf { it.isNotBlank() } ?: "komputer"
                        val prt = f.getOrNull(2)?.toIntOrNull() ?: 5599
                        found[ip] = Found(ip, name, prt)
                    }
                } catch (e: java.net.SocketTimeoutException) {
                    // brak odpowiedzi w tym oknie - pętla sprawdzi czas i ewentualnie wyśle ponownie
                }
            }
        }
        return found.values.toList()
    }
}
