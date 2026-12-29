package testigo.redact

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Un dato escapado o codificado dentro de un texto: se enmascara donde está, y lo demás queda byte a byte. */
class DecodedTest {
    private val all = Redactor(RedactRules.DEFAULT)

    private fun check(vararg cases: Pair<String, String>, redactor: Redactor = all) {
        cases.forEach { (text, expected) ->
            assertEquals(expected, redactor.text(text))
            if (text != expected) assertTrue(redactor.leaks(text).isNotEmpty(), "el leak scan no ve: $text")
            assertEquals(emptyList<Finding>(), redactor.leaks(expected), expected)
        }
    }

    @Test
    fun `despues de un salto de linea escapado`() {
        check(
            """D App: {"log":"POST /login\npassword=Secreta1&x=1"}""" to """D App: {"log":"POST /login\npassword=***&x=1"}""",
            """D App: {"log":"a\r\nAuthorization: Basic cWE6eA==\r\nAccept: json"}""" to """D App: {"log":"a\r\nAuthorization: ***\r\nAccept: json"}""",
            """D App: {"log":"tarjeta\n4111111111111111 ok"}""" to """D App: {"log":"tarjeta\n***1111 ok"}""",
            """D App: {\"log\":\"correo\\nqa.uno@empresa.com\"}""" to """D App: {\"log\":\"correo\\n***\"}""",
        )
    }

    @Test
    fun `los signos que escapan Gson, org json y PHP`() {
        check(
            """D App: {"redirect":"https://x.test/cb?token\u003dop4c0dfg\u0026lang\u003des"}""" to """D App: {"redirect":"https://x.test/cb?token\u003d***\u0026lang\u003des"}""",
            """D App: {"auth":"Bearer AAAAAAAAAAAA0AAAAAAAAAAA\/BBBBBBBBBBBBBBBB"}""" to """D App: {"auth":"Bearer ***"}""",
            """D App: {"m":"qa.uno\u0040empresa.com"}""" to """D App: {"m":"***"}""",
            """D App: <b>qa.uno&#64;empresa.com</b>""" to """D App: <b>***</b>""",
        )
    }

    @Test
    fun `una URL codificada una o dos veces, con parametro delante o sin el`() {
        check(
            "D App: deeplink https%3A%2F%2Fx.test%2Fcb%3Ftoken%3Dop4c0dfg%26lang%3Des" to "D App: deeplink https%3A%2F%2Fx.test%2Fcb%3Ftoken%3D***%26lang%3Des",
            "D App: Authorization%3A%20Bearer%20op4c0dfg" to "D App: Authorization%3A%20***",
            "D App: GET /l?next=https%253A%252F%252Fx.test%252Fcb%253Ftoken%253Dop4c0dfg%2526a%253D1" to
                "D App: GET /l?next=https%253A%252F%252Fx.test%252Fcb%253Ftoken%253D***%2526a%253D1",
        )
        assertEquals(
            "https://a.test/l?next=https%253A%252F%252Fx.test%252Fcb%253Ftoken%253D***%2526a%253D1",
            all.url("https://a.test/l?next=https%253A%252F%252Fx.test%252Fcb%253Ftoken%253Dop4c0dfg%2526a%253D1"),
        )
    }

    @Test
    fun `lo que no lleva datos queda igual`() {
        check(
            """D App: C:\new\table\u00e1 100% listo &amp; &nbsp; %zz %2""" to """D App: C:\new\table\u00e1 100% listo &amp; &nbsp; %zz %2""",
            """D App: {"q":"a%20b","path":"\/v1\/me","html":"\u003cb\u003ehola\u003c\/b\u003e"}""" to
                """D App: {"q":"a%20b","path":"\/v1\/me","html":"\u003cb\u003ehola\u003c\/b\u003e"}""",
        )
    }
}
