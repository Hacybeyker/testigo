package testigo.redact

import testigo.BuildInfo
import testigo.config.RedactConfig
import testigo.config.RedactPreset
import testigo.util.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

class RedactorTest {

    @TempDir
    lateinit var tmp: Path

    private val all = Redactor(RedactRules.DEFAULT)

    /** Un JWT de prueba (header, payload y firma inventados). */
    private val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJxYS11c2VyIn0.c2lnbmF0dXJhLWZhbHNh"

    @Test
    fun `un JWT sembrado en un body queda enmascarado`() {
        val body = """{"data":{"session":"$jwt","name":"QA"}}"""

        val redacted = all.text(body)

        assertEquals("""{"data":{"session":"***","name":"QA"}}""", redacted)
        assertEquals(emptyList<Finding>(), all.leaks(redacted))
    }

    @Test
    fun `sin el preset base el JWT queda y el leak scan lo encuentra`() {
        val withoutBase = Redactor(RedactRules.of(RedactConfig(presets = listOf(RedactPreset.PII, RedactPreset.PAYMENTS))))
        val body = """{"session":"$jwt"}"""

        val redacted = withoutBase.text(body)

        assertEquals(body, redacted)
        assertEquals(listOf(Finding(1, "jwt")), withoutBase.leaks(redacted))
    }

    @Test
    fun `claves JSON a cualquier profundidad, sin distinguir mayusculas ni separadores, sin tocar el resto`() {
        val body = """
            {
              "user": {"Email": "qa@empresa.com", "profile": {"phone_number": 987654321}},
              "Access_Token": "abc123",
              "document": {"type": "DNI", "number": "12345678"},
              "items": [{"password": "x1"}, {"pin": null}],
              "monto": 1234.50
            }
        """.trimIndent()

        val redacted = all.text(body)

        assertEquals(
            """
            {
              "user": {"Email": "***", "profile": {"phone_number": "***"}},
              "Access_Token": "***",
              "document": "***",
              "items": [{"password": "***"}, {"pin": null}],
              "monto": 1234.50
            }
            """.trimIndent(),
            redacted,
        )
        assertTrue(runCatching { Json.parse(redacted) }.isSuccess, "sigue siendo JSON válido")
    }

    @Test
    fun `de una tarjeta quedan los ultimos 4 digitos y el cvv se enmascara entero`() {
        val redacted = all.text("""{"cardNumber":"4111 1111 1111 1111","cvv":"123","nota":"pagó con 5500005555555559"}""")

        assertEquals("""{"cardNumber":"***1111","cvv":"***","nota":"pagó con ***5559"}""", redacted)
    }

    @Test
    fun `un numero que no pasa Luhn o que parece una fecha en ms no es una tarjeta`() {
        val text = "id=4111111111111112 timestamp: 1792180528702"

        assertEquals(text, all.text(text))
    }

    @Test
    fun `en logs enmascara headers, clave=valor, JSON en la linea y JSON escapado`() {
        val logcat = """
            10-16 15:00:00.000  5555  5555 D OkHttp  : Authorization: Bearer abcdefghijklmnopqrstuvwxyz012345
            10-16 15:00:00.001  5555  5555 D OkHttp  : Cookie: session=abc; theme=dark
            10-16 15:00:00.002  5555  5555 D Login   : LoginRequest(user=qa, password=Secreto123, remember=true)
            10-16 15:00:00.003  5555  5555 D OkHttp  : {"user":"qa","password":"Secreto123","otp":123456}
            10-16 15:00:00.004  5555  5555 D Repo    : body={\"token\":\"abc\",\"ok\":true}
            10-16 15:00:00.005  5555  5555 I Perfil  : correo de contacto qa.user+1@empresa.com.pe
            10-16 15:00:00.006  5555  5555 I Http    : GET https://api.qa.example.com/v1/me?access_token=abc&lang=es
        """.trimIndent()

        val redacted = all.text(logcat)

        val lines = redacted.lines()
        assertTrue(lines[0].endsWith("D OkHttp  : Authorization: ***"), lines[0])
        assertTrue(lines[1].endsWith("Cookie: ***"), lines[1])
        assertTrue(lines[2].endsWith("LoginRequest(user=qa, password=***, remember=true)"), lines[2])
        assertTrue(lines[3].endsWith("""{"user":"qa","password":"***","otp":"***"}"""), lines[3])
        assertTrue(lines[4].endsWith("""body={\"token\":\"***\",\"ok\":true}"""), lines[4])
        assertTrue(lines[5].endsWith("correo de contacto ***"), lines[5])
        assertTrue(lines[6].endsWith("/v1/me?access_token=***&lang=es"), lines[6])
        assertEquals(emptyList<Finding>(), all.leaks(redacted))
    }

    @Test
    fun `un string JSON que no es de una clave declarada tambien se revisa`() {
        val redacted = all.text("""{"url":"https://api/x?token=abc","body":"{\"password\":\"x\"}","text":"Email"}""")

        assertEquals("""{"url":"https://api/x?token=***","body":"{\"password\":\"***\"}","text":"Email"}""", redacted)
    }

    @Test
    fun `los valores de las variables pasan a cuatro asteriscos y el leak scan los busca`() {
        val redactor = Redactor(RedactRules.NONE, mapOf("PASSWORD" to "Secreto123", "FLAG" to "true", "CORTA" to "ab"))

        assertEquals("login con **** ok=true ab", redactor.text("login con Secreto123 ok=true ab"))
        assertEquals(listOf(Finding(2, "variable PASSWORD")), redactor.leaks("linea 1\nlinea Secreto123"))
    }

    @Test
    fun `el leak scan encuentra claves con su valor a la vista y dice la linea, nunca el valor`() {
        val text = "ok\n{\"password\": \"abc\"}\nemail=qa@empresa.com\n-----BEGIN RSA PRIVATE KEY-----\nMIIE\n-----END RSA PRIVATE KEY-----"

        val leaks = all.leaks(text)

        assertEquals(
            listOf(
                Finding(2, "clave password"),
                Finding(3, "clave email"),
                Finding(3, "email"),
                Finding(4, "clave privada"),
            ),
            leaks,
        )
        assertFalse(leaks.any { "abc" in it.rule || "qa@" in it.rule })
        assertEquals(emptyList<Finding>(), all.leaks(all.text(text)))
    }

    @Test
    fun `los headers declarados se enmascaran enteros y los del proyecto se suman`() {
        val redactor = Redactor(RedactRules.of(RedactConfig(headers = listOf("X-Session-Token"), jsonKeys = listOf("policyNumber"))))

        assertEquals("***", redactor.header("authorization", "Basic cWE6cWE="))
        assertEquals("***", redactor.header("x-session-token", "abc"))
        assertEquals("application/json", redactor.header("Content-Type", "application/json"))
        assertEquals("""{"policy_number":"***"}""", redactor.text("""{"policy_number":"POL-123"}"""))
    }

    @Test
    fun `el leak scan revisa los archivos de texto del flow, salvo raw, y lista los binarios`() {
        val flow = tmp.resolve("flow").createDirectories()
        flow.resolve("logcat.txt").writeText("ok\nAuthorization: Bearer abcdefghijklmnopqrstuvwxyz012345\n")
        flow.resolve("maestro").createDirectories().resolve("commands.json").writeText("""[{"text":"$jwt"}]""")
        flow.resolve("video.mp4").writeBytes(byteArrayOf(0, 1, 2))
        flow.resolve("raw").createDirectories().resolve("logcat.txt").writeText("password=Secreto123")

        val scan = LeakScanner.scan(flow, all)

        assertEquals(2, scan.scanned)
        assertEquals(
            listOf(
                Leak(Path.of("logcat.txt"), 2, "clave Authorization"),
                Leak(Path.of("logcat.txt"), 2, "bearer"),
                Leak(Path.of("maestro/commands.json"), 1, "jwt"),
            ),
            scan.leaks,
        )
        assertEquals(listOf(Path.of("video.mp4")), scan.unscanned)
    }

    /** Enmascara [text], comprueba que ningún [secrets] quedó a la vista y que el leak scan está de acuerdo. */
    private fun Redactor.hides(text: String, vararg secrets: String): String {
        assertTrue(leaks(text).isNotEmpty(), "el leak scan lo ve sin enmascarar: $text")
        val redacted = text(text)
        secrets.forEach { assertFalse(redacted.contains(it), "queda «$it» en: $redacted") }
        assertEquals(emptyList<Finding>(), leaks(redacted), redacted)
        assertEquals(redacted, text(redacted), "una segunda pasada no cambia nada")
        return redacted
    }

    @Test
    fun `un header con nombre de clave declarada se enmascara, y el leak scan lo ve en un HAR`() {
        listOf("apikey", "token", "Access-Token", "X-Api-Key").forEach { assertEquals("***", all.header(it, "opaco-de-sesion-77"), it) }
        assertEquals("", all.header("token", ""))
        assertEquals("https://app.example.com/cb?token=***&x=1", all.header("Location", "https://app.example.com/cb?token=abc&x=1"))

        val har = """{"headers":[{"name":"apikey","value":"sbp_opaco_0123456789"},{"name":"Accept","value":"*/*"}]}"""
        assertEquals(listOf(Finding(1, "clave apikey")), all.leaks(har))
        assertEquals("""{"headers":[{"name":"apikey","value":"***"},{"name":"Accept","value":"*/*"}]}""", all.hides(har, "sbp_opaco"))
    }

    @Test
    fun `en texto, el valor completo de una clave declarada en cada forma que toma en un log`() {
        assertEquals("headers={Authorization=***, Accept=json}", all.hides("headers={Authorization=Bearer 0f8a9d8e, Accept=json}", "0f8a"))
        assertEquals("token: ***", all.hides("token: Bearer 0f8a9d8e", "0f8a"))
        assertEquals("""LoginRequest(user="qa", password="***")""", all.hides("""LoginRequest(user="qa", password="hunter2")""", "hunter2"))
        assertEquals("Login(user=qa, password=***, remember=true)", all.hides("Login(user=qa, password=mi clave, Clave&2024x, remember=true)", "clave", "2024x"))
        assertEquals("Login(document=***, user=qa)", all.hides("Login(document=Document(type=DNI, number=45678912), user=qa)", "45678912"))
        assertEquals("password=***&x=1", all.hides("password=abc&x=1", "abc"))
        assertEquals("user[password]=***&x=1", all.hides("user[password]=abc&x=1", "abc"))
        assertEquals("Cookie: ***", all.hides("""Cookie: sid="abc"; refresh=xyz789""", "abc", "xyz789"))
        assertEquals("""{"msg":"Cookie: ***","ok":""", all.hides("""{"msg":"Cookie: sid=abc; refresh=xyz","ok":""", "abc", "xyz"))
    }

    @Test
    fun `en texto, un JSON de cualquier nivel de escape, con objetos y sin cerrar`() {
        assertEquals("""D OkHttp: {"document":"***","ok":true}""", all.hides("""D OkHttp: {"document":{"number":"45678912","t":[1]},"ok":true}""", "45678912"))
        assertEquals("""{"query":"mutation { login(password: \"***\") { id } }"}""", all.hides("""{"query":"mutation { login(password: \"hunter2\") { id } }"}""", "hunter2"))
        assertEquals("""x {\\\"token\\\":\\\"***\\\",\\\"a\\\":1}""", all.hides("""x {\\\"token\\\":\\\"abc\\\",\\\"a\\\":1}""", "abc"))
        assertEquals("""{"user":"qa","document":***""".replace("***", "\"***\""), all.hides("{\"user\":\"qa\",\"document\":{\n  \"number\": \"45678912\",\n--- Content truncated ---", "45678912"))
        val cut = "12-28 10:00:00.000 1 1 D OkHttp: {\"refreshToken\":\"s3cr3tTok3n\n12-28 10:00:00.001 1 1 D Otro: listo"
        assertEquals("12-28 10:00:00.000 1 1 D OkHttp: {\"refreshToken\":\"***\n12-28 10:00:00.001 1 1 D Otro: listo", all.hides(cut, "s3cr3t"))
        val open = "12-28 10:00:00.000 1 1 D OkHttp: {\"document\":{\"number\":\"4567\n12-28 10:00:00.001 1 1 D Otro: listo"
        assertTrue(all.hides(open, "4567").endsWith("D Otro: listo"), "un objeto sin cerrar no se lleva las líneas que siguen")
    }

    @Test
    fun `en texto, multipart y XML`() {
        val multipart = "--x\r\nContent-Disposition: form-data; name=\"password\"\r\nContent-Length: 7\r\n\r\nhunter2\r\n--x\r\nContent-Disposition: form-data; name=\"plan\"\r\n\r\nbasico\r\n--x--"
        val redacted = all.hides(multipart, "hunter2")
        assertTrue("\r\n\r\n***\r\n--x" in redacted && "basico" in redacted, redacted)
        assertEquals("<s:login><s:password>***</s:password><plan>1</plan></s:login>", all.hides("<s:login><s:password>hunter2</s:password><plan>1</plan></s:login>", "hunter2"))
    }

    @Test
    fun `un multipart bien enmascarado no es un hallazgo en network txt, que lleva sangria`() {
        val body = "--x\nContent-Disposition: form-data; name=\"email\"\n\nqa@test.com\n--x\nContent-Disposition: form-data; name=\"pin\"\n\n\n--x--"
        val file = all.text(body).lines().joinToString("\n") { "  $it" } + "\n\nResponse headers\n  Content-Type: text/plain\n"

        assertTrue("  ***\n  --x" in file, file)
        assertEquals(emptyList<Finding>(), all.leaks(file))
        assertEquals(1, all.leaks(file.replace("***", "secreto")).size)
    }

    @Test
    fun `una variable igual a una palabra que escribe testigo no deja la evidencia como no apta`() {
        val har = """{"log":{"creator":{"name":"testigo"},"entries":[{"request":{"method":"GET","url":"https://a.b/c","headers":[]}}]}}"""
        val text = "2 llamadas · 0 con error\nHora del dispositivo. Datos\n\n#1  GET  200  10 ms\nhttps://a.b/c\n\nRequest headers\n  a: b\n\nResponse body (text/plain)\n  hola\n"
        for (word in listOf("test", "testigo", "GET", "headers", "request", "Response", "dispositivo")) {
            val redactor = Redactor(RedactRules.NONE, mapOf("AMBIENTE" to word))
            assertEquals(emptyList<Finding>(), redactor.leaks(har), word)
            assertEquals(emptyList<Finding>(), redactor.leaks(text), word)
            assertEquals(1, redactor.leaks(text.replace("hola", "hola $word")).size, word)
            assertEquals(1, redactor.leaks(har.replace("a.b/c", "a.b/$word")).size, word)
        }
        val notes = "Request headers\n  (ninguno registrado)\n\nResponse body (image/png)\n  (imagen: no se incluye)\n\nRequest body\n  (binario: Chucker no lo guarda como texto)\n\nResponse body\n  (vacío)\n"
        val comments = """{"content":{"comment":"imagen: no se incluye en el HAR"},"postData":{"comment":"cuerpo binario: Chucker no lo guarda como texto"}}"""
        for (word in listOf("vacío", "ninguno", "imagen", "binario", "texto", "incluye")) {
            val redactor = Redactor(RedactRules.NONE, mapOf("TIPO" to word))
            assertEquals(emptyList<Finding>(), redactor.leaks(notes) + redactor.leaks(comments), word)
            assertEquals(1, redactor.leaks("$notes\n  hay $word").size, word)
        }
        assertEquals("""{"app":{"name":"****"}}""", Redactor(RedactRules.NONE, mapOf("TIPO" to "app")).document("""{"app":{"name":"app"}}"""))
        val dated = """{"log":{"version":"1.2","creator":{"version":"${BuildInfo.VERSION}"},"entries":[{"startedDateTime":"2026-12-29T01:02:03.123Z","request":{"httpVersion":"HTTP/2.0","url":"https://a.b/c"}}]}}"""
        for (value in listOf("2026", "123", "2.0", "1.2", "0.5", "HTTP")) {
            val redactor = Redactor(RedactRules.NONE, mapOf("DATO" to value))
            assertEquals(emptyList<Finding>(), redactor.leaks(dated), value)
            assertEquals(1, redactor.leaks(dated.replace("a.b/c", "a.b/$value")).size, value)
        }
    }

    @Test
    fun `lo que solo nombra una clave declarada no cambia`() {
        listOf(
            """Error: "Ingresa tu token:", "otro": 1""", "password:", "token = null", "tokenizer=abc", "el token vence hoy",
            """<input type="password" name="password">""", "document.addEventListener('click')", """{"password":"","document":{},"pin":null}""",
        ).forEach { text ->
            assertEquals(text, all.text(text))
            assertEquals(emptyList<Finding>(), all.leaks(text), text)
        }
    }

    @Test
    fun `una variable se enmascara tambien escapada en JSON, en HTML y en una URL`() {
        val redactor = Redactor(RedactRules.NONE, mapOf("PASSWORD" to "Clave&1 \"x\"+ñ"))

        assertEquals("<b>Input text ****</b>", redactor.hides("<b>Input text Clave&amp;1 &quot;x&quot;+ñ</b>", "Clave"))
        assertEquals("<b>****</b>", redactor.hides("<b>Clave&#38;1 &#34;x&#x22;+&#241;</b>", "Clave"))
        assertEquals("GET /a?p=****&z=1", redactor.hides("GET /a?p=Clave%261+%22x%22%2b%C3%B1&z=1", "Clave"))
        assertEquals("GET /a?p=****&z=1", redactor.hides("GET /a?p=Clave%261%20%22x%22%2B%c3%b1&z=1", "Clave"))
        assertEquals("""x {\"p\":\"****\"}""", redactor.hides("""x {\"p\":\"Clave\u00261 \\\"x\\\"+\u00F1\"}""", "Clave"))
        assertEquals("""{"p":"a ****"}""", redactor.hides("""{"p":"a Clave\u00261 \"x\"\u002bñ"}""", "Clave"))
    }

    @Test
    fun `una URL se revisa decodificada`() {
        val redactor = Redactor(RedactRules.DEFAULT, mapOf("USUARIO" to "qa+1@test.com"))

        assertEquals("https://a.com/users?username=****", redactor.url("https://a.com/users?username=qa%2B1%40test.com"))
        assertEquals("https://a.com/u/***/x?lang=es#top", redactor.url("https://a.com/u/otro%40test.com/x?lang=es#top"))
        val variables = redactor.url("https://a.com/graphql?variables=%7B%22password%22%3A%22hunter2%22%7D&op=Login")
        assertFalse("hunter2" in variables, variables)
        assertTrue(variables.endsWith("&op=Login") && "password" in variables, variables)
        assertEquals("/a?user%5Bpassword%5D=***&x=%2F1", redactor.url("/a?user%5Bpassword%5D=abc&x=%2F1"))

        // También en un log, donde la URL es parte de la línea.
        redactor.hides("--> GET https://a.com/g?variables=%7B%22password%22%3A%22hunter2%22%7D&op=x http/1.1", "hunter2")
        assertEquals("user%5Bpassword%5D=***&x=1", redactor.hides("user%5Bpassword%5D=hunter2&x=1", "hunter2"))
        assertEquals("GET /a?q=50%25&t=a%20b", redactor.text("GET /a?q=50%25&t=a%20b"))
        assertEquals("<i>{&quot;password&quot;:&quot;***&quot;}</i>", redactor.hides("<i>{&quot;password&quot;:&quot;hunter2&quot;}</i>", "hunter2"))
    }

    @Test
    fun `una variable numerica no rompe un JSON ni destapa lo que se enmascara por clave`() {
        val redactor = Redactor(RedactRules.DEFAULT, mapOf("PIN" to "1234", "CANTIDAD" to "600"))
        val body = """{"pin":1234,"code":1234,"id":51234,"document":{"number":"45678912"},"nota":"pin 1234"}"""

        assertEquals("""{"pin":"***","code":"****","id":51234,"document":"***","nota":"pin ****"}""", redactor.hides(body, "45678912"))
        // Los números de un archivo de testigo o de Maestro son suyos: una duración, un código de estado.
        val own = """{"flow_timeout_s": 600, "reason": "esperaba 1234"}"""
        assertEquals("""{"flow_timeout_s": 600, "reason": "esperaba ****"}""", redactor.document(own))
        assertEquals(emptyList<Finding>(), redactor.leaks(redactor.document(own)))
        val calls = "1 llamadas · 0 con error\n#1  GET  200  600 ms  10:00:00.000\nhttps://a.com/x\n"
        assertEquals(emptyList<Finding>(), redactor.leaks(calls))
        assertEquals(listOf(Finding(3, "variable CANTIDAD")), redactor.leaks(calls.replace("/x", "/600")))
    }

    @Test
    fun `un archivo grande no desborda la pila ni tarda de mas`() {
        val html = "<input name=\"password\">\n" + "<div class=\"step\">Tap on \"Entrar\" (x=1, y=[2])</div>\n".repeat(60_000) + "<i>{&quot;token&quot;:&quot;abc&quot;}</i>\n"
        val json = "[" + """{"text":"token=abc","bounds":[0,1]},""".repeat(20_000) + "{}]"

        assertTimeoutPreemptively(Duration.ofSeconds(20)) {
            assertTrue(all.text(html).endsWith("&quot;***&quot;}</i>\n"))
            assertFalse("abc" in all.text(json))
            // Un valor de 1 MB, codificado o no, con y sin separadores.
            listOf("aB3".repeat(350_000), "a,;b".repeat(250_000), "%41".repeat(350_000), "a=%41,".repeat(150_000), "[".repeat(1_000_000)).forEach { long ->
                assertTrue(all.text("img=$long password=hunter2").endsWith(" password=***"), long.take(12))
                assertTrue(all.leaks("img=$long password=hunter2").isNotEmpty())
            }
            assertEquals(emptyList<Finding>(), all.leaks(all.text(html)))
        }
    }

    @Test
    fun `una variable con un emoji se enmascara en cada forma`() {
        val redactor = Redactor(RedactRules.NONE, mapOf("PASSWORD" to "Clave\uD83D\uDE00x9"))

        listOf(
            "clave Clave\uD83D\uDE00x9 fin", "<b>Clave&#128512;x9</b>", "<b>Clave&#x1F600;x9</b>", "GET /a?p=Clave%F0%9F%98%80x9&z=1",
            "x {\\\"p\\\":\\\"Clave\\uD83D\\uDE00x9\\\"}", """{"p":"Clave\ud83d\ude00x9"}""",
        ).forEach { redactor.hides(it, "x9") }
    }

    @Test
    fun `un valor con comillas o parentesis dentro se enmascara hasta donde termina`() {
        assertEquals("""x {"msg":"Cookie: ***","ok":true}""", all.hides("""x {"msg":"Cookie: sid=\"abc\"; refresh=xyz789","ok":true}""", "abc", "xyz789"))
        assertEquals("Login(user=qa, password=***, remember=true)", all.hides("""Login(user=qa, password=ab"cd ef, remember=true)""", "cd", "ef"))
        assertEquals("Login(user=qa, password=***, remember=true)", all.hides("Login(user=qa, password=ab)cd, remember=true)", "cd"))
        assertEquals("""x {"msg":"Login(user=qa, password=***)","ok":true}""", all.hides("""x {"msg":"Login(user=qa, password=a\"b c)","ok":true}""", "b c"))
        assertEquals("password: *** fin", all.hides("""password: ab"cd'ef fin""", "cd", "ef"))
        assertEquals("password: *** fin", all.hides("password: ab;cd<9f>gh)ij fin", "cd", "9f", "gh", "ij"))
        assertEquals("password: *** fin", all.hides("password: ab&cd,ef fin", "cd", "ef"))
        // Lo que sigue al valor no se pierde.
        assertEquals("<a href=\"/x?token=***\">ver</a>", all.hides("<a href=\"/x?token=abc\">ver</a>", "abc"))
        assertEquals("<i>token=***</i>", all.hides("<i>token=abc</i>", "abc"))
        assertEquals("f('token=***', 1)", all.hides("f('token=abc', 1)", "abc"))
        assertEquals("token=***; Path=/", all.hides("token=abc; Path=/", "abc"))
        assertEquals("""x {\\"a\\":\\"token=***\\",\\"b\\":1}""", all.hides("""x {\\"a\\":\\"token=abc\\",\\"b\\":1}""", "abc"))
        assertEquals("(token=***).x", all.hides("(token=abc).x", "abc"))
    }

    @Test
    fun `una URL mal codificada o cortada tambien se revisa`() {
        assertEquals("/a?password=***&x=1", all.url("/a?password=hunter2%&x=1"))
        assertEquals("/a?user%5Bpassword%5D=***", all.url("/a?user%5Bpassword%5D=hunter2%4"))
        assertEquals("/a?user%5Bpassword%5D=***&q=50%", all.hides("/a?user%5Bpassword%5D=hunter2%zz&q=50%", "hunter2"))
        all.hides("--> GET https://a.com/g?variables=%7B%22password%22%3A%22hunter2%2", "hunter2")
        all.hides("--> GET https://a.com/g?variables=%7B%22a%22%3A(1)%2C%22password%22%3A%22hunter2%22%7D x", "hunter2")
        assertEquals("/a?q=100%&r=5%2", all.url("/a?q=100%&r=5%2"))
    }

    @Test
    fun `varios pares en un mismo texto codificado se revisan por separado`() {
        assertEquals("user=qa;password=***", all.hides("user=qa;password=my%20secret", "my", "secret"))
        assertEquals("a=1,user%5Bpassword%5D=***", all.hides("a=1,user%5Bpassword%5D=my%20secret", "my", "secret"))
        assertEquals("a=%20;b;password=***,c=2", all.hides("a=%20;b;password=my%20secret,c=2", "my", "secret"))
    }

    @Test
    fun `un apostrofo antes de una clave no corta su valor`() {
        assertEquals("I don't know, Cookie: ***", all.hides("I don't know, Cookie: a='abc'; b=xyz", "abc", "xyz"))
        assertEquals("l'app: Cookie: ***", all.hides("l'app: Cookie: a=abc'; b=xyz", "abc", "xyz"))
        assertEquals("'x Cookie: ***", all.hides("'x Cookie: a='abc'; b=xyz", "abc", "xyz"))
        assertEquals("don't Login(user=qa, password=***, ok=true)", all.hides("don't Login(user=qa, password=ab' cd ef, ok=true)", "cd", "ef"))
        assertEquals("5\" Cookie: ***", all.hides("5\" Cookie: a=\"abc\"; b=xyz", "abc", "xyz"))
        assertEquals("log('Cookie: ***')", all.hides("log('Cookie: sid=abc')", "abc"))
    }
}
