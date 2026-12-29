package testigo.redact

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import java.time.Duration

/** Chucker guarda hasta 250.000 caracteres de un body: ninguno puede hacer que un flow tarde minutos en cerrarse. */
class RedactSpeedTest {

    @Test
    fun `un body raro no tarda de forma cuadratica`() {
        val redactor = Redactor(RedactRules.DEFAULT, mapOf("PIN" to "1234", "USUARIO" to "qauser01"))
        val log = "12-29 10:00:00.123  4321  4350 D OkHttp  : "
        listOf(
            "password: {\n", "password: {\"\n", "\"document\": [\n", "token=(\n", "(password=a)b", "Content-Disposition: x ", "-----BEGIN PRIVATE KEY-----\n",
            "$log\"document\": {\n", "\\", "password=<abc>", "{\"name\":\"", "://a:", "%40", "\\u0025", "1234 ", "token: ", "[Authorization:a, ",
        ).forEach { unit ->
            val text = unit.repeat(SIZE / unit.length)
            // En una máquina libre, cada pasada tarda menos de un segundo; con margen para el CI.
            assertTimeoutPreemptively(Duration.ofSeconds(10), { redactor.leaks(redactor.text(text)) }, "tarda de más: $unit")
        }
    }

    @Test
    fun `un log grande tampoco, ni desborda la pila`() {
        val redactor = Redactor(RedactRules.DEFAULT)
        val log = "12-29 10:00:00.123  4321  4350 D OkHttp  : "
        listOf("(password=a)b\n", "token=aToken{a ", "<token>\n", "$log<token>\n", "<b>a<c ").forEach { unit ->
            val text = unit.repeat(LOG_SIZE / unit.length)
            assertTimeoutPreemptively(Duration.ofSeconds(15), { redactor.leaks(redactor.text(text)) }, "tarda de más: $unit")
        }
        assertEquals("token: ***", redactor.text("token: " + "12 255 34 ".repeat(20_000)).trim())
    }

    private companion object {
        const val SIZE = 250_000
        const val LOG_SIZE = 1_500_000
    }
}
