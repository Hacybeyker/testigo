package testigo.network.proxy

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.UnknownHostException

/** A dónde conecta el proxy. Lo que para la app es «esta máquina» es el dispositivo: nunca la de quien corre testigo. */
class UpstreamTest {

    private class Sent : IOException()

    /** El puerto con el que se pidió llegar al dispositivo, o null si la conexión fue por otro lado. */
    private fun devicePort(host: String, environment: Map<String, String> = emptyMap(), names: Map<String, String> = emptyMap()): Int? {
        var asked: Int? = null
        val upstream = Upstream(
            environment,
            deviceLoopback = { port -> asked = port; throw Sent() },
            resolve = { name -> names[name]?.split(' ')?.map { InetAddress.getByName(it) } ?: throw UnknownHostException(name) },
        )
        assertThrows(IOException::class.java) { upstream.connect(host, 1, tls = false).socket.close() }
        return asked
    }

    @Test
    fun `cualquier forma de decir 127_0_0_1 lleva al dispositivo`() {
        listOf("localhost", "LocalHost", "localhost.", "api.localhost", "127.0.0.1", "127.0.0.2", "0.0.0.0", "::1", "::", "::ffff:127.0.0.1", "0:0:0:0:0:0:0:1")
            .forEach { assertEquals(1, devicePort(it), it) }
    }

    @Test
    fun `un nombre que apunta a 127_0_0_1 tambien, porque se mira la direccion y no el nombre`() {
        assertEquals(1, devicePort("rebind.example.com", names = mapOf("rebind.example.com" to "127.0.0.1")))
        assertEquals(1, devicePort("rebind.example.com", names = mapOf("rebind.example.com" to "0.0.0.0")))
        assertEquals(1, devicePort("rebind.example.com", names = mapOf("rebind.example.com" to "192.0.2.7 127.0.0.1")), "basta una de sus direcciones")
        assertEquals(null, devicePort("noexiste.example.com"))
    }

    @Test
    fun `una direccion que cada programa lee distinto no se usa, tampoco a traves de un proxy`() {
        listOf("0177.0.0.1", "0x7f.0.0.1", "0x7f000001", "017700000001", "2130706433", "127.1").forEach { host ->
            val upstream = Upstream(mapOf("HTTP_PROXY" to "http://127.0.0.1:1"), deviceLoopback = { error("llegó al dispositivo") }, resolve = { error("se resolvió") })
            assertTrue("no es una dirección IP completa" in assertThrows(UnknownHostException::class.java) { upstream.connect(host, 80, tls = false) }.message!!, host)
        }
    }

    @Test
    fun `con el proxy de la red, 127_0_0_1 sigue siendo el dispositivo`() {
        val proxy = mapOf("HTTP_PROXY" to "http://192.0.2.1:3128")
        listOf("localhost", "127.0.0.2", "::1").forEach { assertEquals(1, devicePort(it, proxy), it) }

        // Uno que corre en esta máquina, como Charles, devolvería la conexión a esta misma máquina.
        val here = mapOf("HTTP_PROXY" to "http://127.0.0.1:1")
        val names = mapOf("rebind.example.com" to "127.0.0.1", "api.example.com" to "192.0.2.7")
        assertEquals(1, devicePort("rebind.example.com", here, names))
        assertEquals(null, devicePort("api.example.com", here, names))
        assertEquals(null, devicePort("solo-lo-conoce-el-proxy.example.com", here, names))
    }

    @Test
    fun `se resuelve una sola vez, y se conecta a esa direccion`() {
        ServerSocket(0, 10, InetAddress.getLoopbackAddress()).use { server ->
            var times = 0
            val upstream = Upstream(
                emptyMap(),
                redirect = { host, _ -> if (host == "10.0.2.2") InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort) else null },
                deviceLoopback = { InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort) },
                resolve = { times++; if (times == 1) listOf(InetAddress.getByName("127.0.0.1")) else error("se resolvió otra vez") },
            )
            upstream.connect("rebind.example.com", 80, tls = false).socket.use { assertEquals(server.localPort, it.port) }
            assertEquals(1, times)
            // La máquina de un emulador es un permiso explícito: no pasa por aquí.
            upstream.connect("10.0.2.2", 80, tls = false).socket.use { assertEquals(server.localPort, it.port) }
            assertEquals(1, times)
        }
    }
}
