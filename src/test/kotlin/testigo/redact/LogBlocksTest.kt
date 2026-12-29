package testigo.redact

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Un body que sigue en el mensaje siguiente de logcat: OkHttp escribe uno por línea y parte los de más de 4000 caracteres. */
class LogBlocksTest {
    private val all = Redactor(RedactRules.DEFAULT)

    private fun log(lines: List<String>, thread: String = "4321  4350", tag: String = "D OkHttp  "): List<String> =
        lines.mapIndexed { i, line -> "12-29 10:00:00.%03d  $thread $tag: $line".format(i) }

    private fun check(expected: List<String>, original: List<String>) {
        val text = original.joinToString("\n")
        val masked = all.text(text)
        assertEquals(expected.joinToString("\n"), masked)
        assertTrue(all.leaks(text).isNotEmpty(), "el leak scan no ve el original")
        assertEquals(emptyList<Finding>(), all.leaks(masked))
    }

    @Test
    fun `un objeto y una lista de un JSON con sangria se enmascaran en cada linea`() {
        check(
            log(listOf("{", """  "document": "***"""", "    ***", "    ***", "  ***,", """  "ok": true""", "}")),
            log(listOf("{", """  "document": {""", """    "type": "DNI",""", """    "number": "45678912"""", "  },", """  "ok": true""", "}")),
        )
    }

    @Test
    fun `un campo multipart`() {
        val head = listOf("--b0undary", """Content-Disposition: form-data; name="password"""", "Content-Length: 8", "")
        val tail = listOf("--b0undary--")

        check(log(head + "***" + tail), log(head + "Secreta1" + tail))
    }

    @Test
    fun `un valor partido a los 4000 caracteres, con otro hilo en medio`() {
        val password = ""","password":"Secreta1"""
        val first = """{"data":"${"x".repeat(4000 - 9 - password.length)}$password"""
        assertEquals(4000, first.length)
        val other = log(listOf("cuadro en 12 ms"), thread = "4321  4400", tag = "I Choreographer")

        check(
            log(listOf(first.removeSuffix("Secreta1") + "***\"")) + other + log(listOf("""***,"ok":true}""")),
            log(listOf(first)) + other + log(listOf("""larga","ok":true}""")),
        )
    }

    @Test
    fun `un objeto que no cierra no se lleva los mensajes que siguen`() {
        val text = log(listOf("[Http] inicio", """[Http] "document": {"type":"DNI"""", "[Http] GET /v1/me", "[Http] listo")).joinToString("\n")

        assertEquals(text.replace("""{"type":"DNI"""", "\"***\""), all.text(text))
    }

    @Test
    fun `dos mensajes que no siguen uno al otro no se juntan`() {
        val text = (log(listOf("Ingresa tu token:")) + log(listOf("listo")) + log(listOf("password:"), tag = "D Login") + log(listOf("fin"), tag = "D Login")).joinToString("\n")

        assertEquals(text, all.text(text))
        assertEquals(emptyList<Finding>(), all.leaks(text))
    }
}
