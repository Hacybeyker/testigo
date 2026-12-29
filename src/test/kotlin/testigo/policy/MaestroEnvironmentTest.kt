package testigo.policy

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.nio.file.Path
import kotlin.io.path.readText

class MaestroEnvironmentTest {

    @Test
    fun `quita lo que habilita envios y cierra la red al final de las opciones de la JVM`() {
        val env = mutableMapOf(
            "MAESTRO_CLOUD_API_KEY" to "k", "MAESTRO_CLI_AI_KEY" to "k", "MAESTRO_API_URL" to "https://api.example.com",
            "MAESTRO_OPTS" to "-Xmx2g -Dhttps.proxyHost=proxy.example.com", "PATH" to "/bin",
        )

        MaestroEnvironment.applyTo(env)

        assertFalse(env.keys.any { MaestroEnvironment.isRemoved(it) }, env.toString())
        assertEquals("http://127.0.0.1:9", env["MAESTRO_API_URL"])
        assertEquals("-Xmx2g -Dhttps.proxyHost=proxy.example.com ${MaestroEnvironment.NO_NETWORK}", env["MAESTRO_OPTS"])
        assertEquals("/bin", env["PATH"])
        assertEquals(MaestroEnvironment.NO_NETWORK, mutableMapOf("MAESTRO_OPTS" to " ").also(MaestroEnvironment::applyTo)["MAESTRO_OPTS"])
    }

    @Test
    fun `el proxy cerrado gana aunque la terminal traiga otro proxy o una comilla suelta`() {
        fun env(vararg pairs: Pair<String, String>) = mutableMapOf(*pairs).also(MaestroEnvironment::applyTo)
        val closed = MaestroEnvironment.NO_NETWORK

        assertEquals("-Dhttps.proxyHost=corp $closed", env("_JAVA_OPTIONS" to "-Dhttps.proxyHost=corp")["_JAVA_OPTIONS"])
        assertEquals("-Da=b $closed", env("JAVA_OPTS" to "-Dx=/Users/o'brien/ca.jks", "JAVA_TOOL_OPTIONS" to "-Da=b")["JAVA_TOOL_OPTIONS"])
        assertEquals(closed, env("MAESTRO_OPTS" to "-Dx=\"a b")["JAVA_TOOL_OPTIONS"])
        assertEquals(setOf("JAVA_OPTS", "MAESTRO_OPTS") + MaestroEnvironment.REQUIRED.keys, env("JAVA_OPTS" to "-Xmx1g").keys)
    }

    @Test
    fun `de la terminal pasan a los flows las variables MAESTRO, salvo las del runner`() {
        val shell = mapOf("MAESTRO_CLAVE" to "a", "MAESTRO_OPTS" to "b", "MAESTRO_API_URL" to "c", "MAESTRO_CLI_AI_KEY" to "d", "PATH" to "e")

        assertEquals(mapOf("MAESTRO_CLAVE" to "a", "MAESTRO_OPTS" to "b"), MaestroEnvironment.passedToFlows(shell))
        assertEquals(mapOf("MAESTRO_CLAVE" to "a"), MaestroEnvironment.toMask(shell + ("MAESTRO_DRIVER_STARTUP_TIMEOUT" to "60000")), "un ajuste de Maestro no es un dato del flow")
    }

    @Test
    fun `con esas opciones la JVM solo va directo a esta maquina`() {
        val options = Regex("-D([^= ]+)=([^ ]+)").findAll(MaestroEnvironment.NO_NETWORK).associate { it.groupValues[1] to it.groupValues[2] }
        val before = options.keys.associateWith { System.getProperty(it) }
        try {
            options.forEach { (name, value) -> System.setProperty(name, value) }
            fun direct(url: String) = ProxySelector.getDefault().select(URI(url)).all { it.type() == Proxy.Type.DIRECT }

            for (url in listOf("http://localhost:8080/a", "http://127.0.0.1:9/a", "https://[::1]:8443/a")) assertTrue(direct(url), url)
            for (url in listOf("http://example.com/a", "https://example.com/a", "http://localhost.example.com/a", "http://10.0.0.5/a")) {
                assertFalse(direct(url), url)
            }
        } finally {
            before.forEach { (name, value) -> if (value == null) System.clearProperty(name) else System.setProperty(name, value) }
        }
    }

    @Test
    fun `setup no escribe el proxy cerrado en la terminal, donde maestro si puede necesitar la red`() {
        assertFalse(MaestroEnvironment.REQUIRED.keys.any { it == "MAESTRO_OPTS" })
    }

    @Test
    fun `maestro-local fija el mismo entorno`() {
        val script = Path.of("skills/testigo-flows/scripts/maestro-local.sh").readText()

        assertTrue(MaestroEnvironment.NO_NETWORK in script)
        MaestroEnvironment.REQUIRED.forEach { (name, value) -> assertTrue("export $name=$value\n" in script, name) }
    }
}
