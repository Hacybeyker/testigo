package testigo.config

import org.junit.jupiter.api.Assertions.assertFalse
import testigo.TestigoException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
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
        assertEquals("línea 2, columna 3: app lleva sus claves debajo, con sangría y sin el guion de una lista", error("app:\n  - artifact: x\n"))
    }

    @Test
    fun `los errores de todo el archivo tambien salen en espanol`() {
        val keys = "app, defaults, evidence, flows, maestro, network, redact, version, video"
        assertEquals("línea 1, columna 1: no existe la clave «app.artifact». Escribe app: y debajo, con sangría, artifact:. Van: alerts, $keys", error("app.artifact: x.apk\n"))
        assertFalse("Escribe flows:" in error("flows.dir: casos/\n"), "flows lleva un valor, no claves")
        assertTrue("Escribe signing: y debajo, con sangría, alias:." in error("app:\n  signing.alias: a\n"))
        val shape = "línea 1, columna 1: el archivo lleva claves con su valor, como version: 1 (con un espacio después de los dos puntos)"
        assertEquals(listOf(shape, shape), listOf(error("version:1\n"), error("- flows\n")))
        assertEquals("línea 1, columna 1: el archivo no tiene ninguna clave", error("---\n"))
        assertEquals("testigo.yaml: a app.signing le falta alias y password_env", error("app:\n  signing:\n    keystore: a.jks\n"))
        assertTrue("falta app.signing.password_env" in error("app:\n  signing:\n    keystore: a.jks\n    alias: a\n"))
        assertTrue("no admite anclas" in error("flows: &a flows/\n"))
        assertTrue("usa comillas simples" in error("evidence:\n  ticket_pattern: \"TAB-\\d+\"\n"))
        val unclosed = error("redact:\n  json_keys: [\"DATABASE_ID]\n")
        assertTrue("el YAML está mal escrito cerca de aquí" in unclosed && "tabulador" !in unclosed, unclosed)
    }

    @Test
    fun `un archivo con BOM o solo con comentarios se lee, y uno que no es texto lo dice`() {
        assertEquals("casos/", ConfigLoader.parse("\uFEFFflows: casos/\n", "testigo.yaml").flows)
        assertEquals(ProjectConfig(), ConfigLoader.parse("\uFEFF# nada\n\n# todavía\n  # app: pendiente\n", "testigo.yaml"))
        assertTrue("testigo.yaml no se puede leer: guárdalo como texto en UTF-8" in error("flows: a\u0001b\n"))
    }
}
