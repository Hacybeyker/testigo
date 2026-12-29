package testigo.config

import testigo.TestigoException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ConfigErrorsTest {

    private fun error(yaml: String): String =
        assertThrows<TestigoException> { ConfigLoader.parse(yaml, "testigo.yaml") }.message!!.removePrefix("testigo.yaml, ")

    @Test
    fun `una clave mal escrita dice cual es la correcta`() {
        assertEquals(
            "línea 1, columna 1: no existe la clave «netwrok». ¿Querías escribir network? " +
                "Van: alerts, app, defaults, evidence, flows, maestro, network, redact, version, video",
            error("netwrok:\n  capture: none\n"),
        )
        assertEquals("línea 2, columna 3: no existe la clave «bitrate» dentro de video. Van: bitrate_mbps", error("video:\n  bitrate: 8\n"))
    }

    @Test
    fun `un valor que no va dice cuales van`() {
        assertEquals(
            "línea 2, columna 12: defaults.profile no puede ser «evidenca». ¿Querías escribir evidencia? Se acepta: dev, evidencia, smoke",
            error("defaults:\n  profile: evidenca\n"),
        )
        assertEquals("línea 2, columna 17: video.bitrate_mbps va con un número entero, no «alta»", error("video:\n  bitrate_mbps: alta\n"))
        assertEquals("línea 2, columna 12: redact.enabled va con true o false, no «si»", error("redact:\n  enabled: si\n"))
    }

    @Test
    fun `una forma que no va dice cual es`() {
        assertEquals("línea 1, columna 6: app lleva sus claves debajo, con sangría, y no un valor al lado", error("app: build/app.apk\n"))
        assertEquals("línea 1, columna 8: flows va con un solo valor, no con una lista ni con claves debajo", error("flows: [a, b]\n"))
        assertEquals("línea 2, columna 10: network.hosts va con una lista, aunque sea de uno: [valor]", error("network:\n  hosts: api.example.com\n"))
        assertEquals("línea 2, columna 1: hay un tabulador: en YAML la sangría va con espacios", error("app:\n\tartifact: x.apk\n"))
        assertEquals("línea 2, columna 1: la clave «flows» está dos veces: ya estaba en la línea 1", error("flows: a/\nflows: b/\n"))
        assertEquals("línea 1, columna 5: app está sin valor: escribe uno o quita la línea", error("app:\nflows: a/\n"))
    }
}
