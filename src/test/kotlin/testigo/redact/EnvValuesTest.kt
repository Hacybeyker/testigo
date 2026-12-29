package testigo.redact

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Los valores de las variables de los flows, buscados en la evidencia. */
class EnvValuesTest {
    private fun redactor(vararg env: Pair<String, String>) = Redactor(RedactRules.NONE, env.toMap())

    private fun check(redactor: Redactor, vararg cases: Pair<String, String>) {
        cases.forEach { (text, expected) ->
            assertEquals(expected, redactor.text(text))
            assertEquals(text != expected, redactor.leaks(text).isNotEmpty(), text)
            assertEquals(emptyList<Finding>(), redactor.leaks(expected), expected)
        }
    }

    @Test
    fun `un valor corto se enmascara solo si va suelto`() {
        check(
            redactor("CVV" to "123", "PAIS" to "per", "COD" to "404"),
            "total 51234 ms, cvv 123, cvv=123." to "total 51234 ms, cvv ****, cvv=****.",
            "wrapper superior permiso pais=per" to "wrapper superior permiso pais=****",
            """D App: {"log":"cvv\n123"}""" to """D App: {"log":"cvv\n****"}""",
            "GET /v1?q=cvv%20123&id=1404" to "GET /v1?q=cvv+****&id=1404",
        )
    }

    @Test
    fun `la hora, el proceso y el hilo de logcat no son el valor de una variable`() {
        check(
            redactor("CVV" to "123", "PIN" to "4321"),
            "12-29 10:00:00.123  4321  4321 D App: listo" to "12-29 10:00:00.123  4321  4321 D App: listo",
            "12-29 10:00:00.123  4321  4321 D App: pin 4321\n12-29 10:00:00.124  4321  4321 D App: a%20b" to
                "12-29 10:00:00.123  4321  4321 D App: pin ****\n12-29 10:00:00.124  4321  4321 D App: a%20b",
        )
    }

    @Test
    fun `un valor largo se busca con otras mayusculas, y un numero tambien escrito en grupos`() {
        check(
            redactor("USUARIO" to "qauser01", "TELEFONO" to "987654321", "DNI" to "45678912"),
            "usuario QAUSER01 y xQaUser01y" to "usuario **** y x****y",
            "llama al 987 654 321 o al +51987654321" to "llama al **** o al +51****",
            "DNI 45.678.912 y 4567-8912" to "DNI **** y ****",
            "DNI 45.678.913" to "DNI 45.678.913",
        )
    }
}
