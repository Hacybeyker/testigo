package testigo.redact

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Un HTML enmascarado sigue siendo el mismo HTML: `report.html` se abre en el navegador. */
class HtmlRedactTest {
    private val all = Redactor(RedactRules.DEFAULT)

    private fun page(body: String) = "<!DOCTYPE html>\n<html><head><title>login</title></head><body>$body</body></html>"

    private fun check(vararg cases: Pair<String, String>, redactor: Redactor = all) {
        cases.forEach { (body, expected) ->
            assertEquals(page(expected), redactor.text(page(body)))
            if (body != expected) assertTrue(redactor.leaks(page(body)).isNotEmpty(), "el leak scan no ve: $body")
            assertEquals(emptyList<Finding>(), redactor.leaks(page(expected)), expected)
        }
    }

    /** Como escribe Maestro 2.11 cada paso: el texto, sus cierres y la duración en una sola línea. */
    private fun step(text: String) =
        """<div class="step-item"><div class="step-header"><span><span class="step-name">$text</span></span><span class="badge">120ms</span></div></div>"""

    @Test
    fun `un paso que nombra una clave no se lleva las etiquetas que siguen`() {
        check(
            step("Tap on &quot;Password: &quot;") to step("Tap on &quot;Password: &quot;"),
            step("Assert that &quot;Ingresa tu PIN:&quot; is visible") to step("Assert that &quot;Ingresa tu PIN:&quot; is visible"),
            step("Input text Authorization: Bearer abc") to step("Input text Authorization: ***"),
            step("Input text qa.uno@empresa.com") to step("Input text ***"),
            step("Input text token=a&amp;lang=es") to step("Input text token=***&amp;lang=es"),
        )
    }

    @Test
    fun `lo que no cambia queda byte a byte`() {
        val html = page("""${step("Assert that &quot;a &lt;b&gt; &amp; c&#39;s&quot; is visible")}<img src='x.png'><!-- fin --><script>if (a < b && c) { go("x") }</script>""")

        assertEquals(html, all.text(html))
    }

    @Test
    fun `los atributos, los scripts, los comentarios y los campos con nombre tambien se revisan`() {
        check(
            """<a href="https://api.test/cb?token=op4c0&amp;lang=es">ok</a>""" to """<a href="https://api.test/cb?token=***&amp;lang=es">ok</a>""",
            """<input type="hidden" name="_token" value="op4c0dfg">""" to """<input type="hidden" name="_token" value="***">""",
            """<meta name="access-token" content="op4c0dfg">""" to """<meta name="access-token" content="***">""",
            """<textarea name="password">Secreta1</textarea>""" to """<textarea name="password">***</textarea>""",
            """<script>window.state = {"accessToken":"op4c0","ok":1}</script>""" to """<script>window.state = {"accessToken":"***","ok":1}</script>""",
            "<!-- token=op4c0 -->" to "<!-- token=*** -->",
            """<p title="qa.uno@empresa.com">hola</p>""" to """<p title="***">hola</p>""",
        )
    }

    @Test
    fun `un signo menor que nadie escapo es parte del valor, no una etiqueta`() {
        check(
            "<p>password=Zx9Q<wK7v</p>" to "<p>password=***</p>",
            """<table><td>{"password":"<Zx9QwK7v>"}</td></table>""" to """<table><td>{&quot;password&quot;:&quot;***&quot;}</td></table>""",
            "<p>si a < b && c</p><b>password=abc</b>" to "<p>si a < b && c</p><b>password=***</b>",
        )
    }

    @Test
    fun `una variable con un signo de HTML se enmascara en el reporte`() {
        val redactor = Redactor(RedactRules.DEFAULT, mapOf("CLAVE_QA" to "S3creta&<1>"))

        check(step("Input text S3creta&amp;&lt;1&gt;") to step("Input text ****"), redactor = redactor)
    }
}
