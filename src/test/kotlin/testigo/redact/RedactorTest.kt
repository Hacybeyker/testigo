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
        assertEquals("""<map><string name="access_token">***</string><int name="n" value="1"/></map>""", all.hides("""<map><string name="access_token">hunter2</string><int name="n" value="1"/></map>""", "hunter2"))
        assertEquals("""<param name="password" value="***"/>""", all.hides("""<param name="password" value="hunter2"/>""", "hunter2"))
        for (value in listOf("\"hunter2'x\"", "'hunter2\"x'", "\"hunter2>x\"", "\"a<hunter2\"")) {
            all.hides("<param name=\"password\" value=$value/>", "hunter2")
            all.hides("<param value=$value name='password'/>", "hunter2")
        }
        all.hides("<param name=\"password\" value=hunter2/>", "hunter2")
        all.hides("<param name=\"password\" value=\"hunter2 x", "hunter2")
        all.hides("<entry key=\"token\">hunter2</entry>", "hunter2")
        assertEquals("<p name=\"plan\" value=\"a>b\"/> <x name=\"password\"/> y", all.text("<p name=\"plan\" value=\"a>b\"/> <x name=\"password\"/> y"))
        all.hides("<param label=\"a>b\" name=\"password\" value=\"hunter2\"/>", "hunter2")
        assertEquals("<login><password>***", all.hides("<login><password>hunter2", "hunter2"), "un body cortado")
        val usage = "uso: entrar <usuario> <password>\notra línea"
        assertEquals(usage, all.text(usage))
        all.hides("--x\nContent-Disposition: form-data; name=password\n\nhunter2\n--x--", "hunter2")
        all.hides("--x\nContent-Disposition: form-data; name='password'\n\nhunter2\n--x--", "hunter2")
        // Un valor que empieza como un separador, o que trae líneas que se le parecen.
        val dashes = "--x\nContent-Disposition: form-data; name=\"password\"\n\n--hunter2\n--x\nContent-Disposition: form-data; name=\"plan\"\n\nbasico\n--x--"
        assertTrue("\n\n***\n--x\n" in all.hides(dashes, "hunter2") && "basico" in all.text(dashes), all.text(dashes))
        val certificate = "--x\nContent-Disposition: form-data; name=\"secret\"\n\n-----BEGIN CERTIFICATE-----\nhunter2\n-----END CERTIFICATE-----\n--x--"
        assertEquals("--x\nContent-Disposition: form-data; name=\"secret\"\n\n***\n--x--", all.hides(certificate, "hunter2"))
        val empty = "--x\nContent-Disposition: form-data; name=\"password\"\n\n--x\nContent-Disposition: form-data; name=\"plan\"\n\nbasico\n--x--"
        assertEquals(empty, all.text(empty))
    }

    @Test
    fun `en texto, un XML cortado, anidado o citado en un log`() {
        assertEquals("<r><password>***", all.hides("<r><password>hunter2</passw", "hunter2"))
        assertEquals("<r><document>***", all.hides("<r><document><tipo>DNI</tipo><numero>hunter2", "hunter2"))
        assertEquals("<r><token>***</token><plan>1</plan></r>", all.hides("<r><token><token>hunter2</token></token><plan>1</plan></r>", "hunter2"))
        assertEquals("<r><token/><plan>1</plan></r>", all.text("<r><token/><plan>1</plan></r>"))
        assertEquals("""I App: <param name=\"password\" value=\"***\"/> x""", all.hides("""I App: <param name=\"password\" value=\"mi hunter2 larga\"/> x""", "hunter2"))
        val log = "falta <string name=\"token\"> en values\nuna línea\n<string name=\"titulo\">Hola</string>"
        assertEquals(log, all.text(log), "ese </string> es de otra etiqueta")
        // Una línea que logcat cortó: hasta su final, aunque más abajo haya otro completo.
        for (rest in listOf("", "\nI App: <r><password>hunter3</password></r>")) {
            val masked = all.hides("I App: <r><password>hunter2-largo\nI App: pantalla normal$rest", "hunter2", "largo", "hunter3")
            assertTrue(masked.startsWith("I App: <r><password>***\nI App: pantalla normal"), masked)
        }
        // Un HTML que nombra una etiqueta no es un XML cortado.
        val page = "<!DOCTYPE html><html><body><p>Falta <token> en el header.</p><p>Código: 1234</p></body></html>"
        assertEquals(page, all.text(page))
        assertEquals("<r><token>***</token><plan>1</plan></r>", all.hides("<r><token><token/>hunter2</token><plan>1</plan></r>", "hunter2"))
        // Un body cortado y otro completo, en el mismo network.txt.
        val file = "Response body (text/xml)\n  ${all.text("<r><password>hunt")}\n\nResponse body (text/xml)\n  ${all.text("<r><password>hunter2</password></r>")}\n"
        assertEquals(emptyList<Finding>(), all.leaks(file), file)
    }

    @Test
    fun `un campo que ya venia enmascarado no tapa el que tiene adentro o despues`() {
        for (text in listOf(
            "<token>***\n<password>S3cret-9</password></token>",
            "<string name=\"token\">***\n<item name=\"password\">S3cret-9</item></string>",
            "Content-Disposition: form-data; name=\"token\"\r\n\r\n***\nContent-Disposition: form-data; name=\"password\"\r\n\r\nS3cret-9",
        )) all.hides(text, "S3cret-9")
    }

    @Test
    fun `un multipart bien enmascarado no es un hallazgo en network txt, que lleva sangria`() {
        val body = "--x\nContent-Disposition: form-data; name=\"email\"\n\nqa@test.com\n--x\nContent-Disposition: form-data; name=\"pin\"\n\n\n--x--"
        val file = all.text(body).lines().joinToString("\n") { "  $it" } + "\n\nResponse headers\n  Content-Type: text/plain\n"

        assertTrue("  ***\n  --x" in file, file)
        assertEquals(emptyList<Finding>(), all.leaks(file))
        assertEquals(1, all.leaks(file.replace("***", "secreto")).size)
        val cut = "Request body\n  --x\n  Content-Disposition: form-data; name=\"password\"\n  Conte\n\nResponse headers\n  a: b\n"
        assertEquals(emptyList<Finding>(), all.leaks(cut), "cortado antes del valor: lo que sigue es otra sección")
        // Cortado en el valor: ya enmascarado, no se lleva la llamada que sigue ni es un hallazgo.
        val open = "Request body\n  ${all.text("--x\nContent-Disposition: form-data; name=\"password\"\n\nhunt").replace("\n", "\n  ")}\n\n${"─".repeat(40)}\n#2  GET  200  1 ms\n"
        assertEquals(emptyList<Finding>(), all.leaks(open), open)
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
        val notes = "Request headers\n  (ninguno registrado)\n\nResponse body (image/png)\n  (imagen: no se incluye)\n\nRequest body\n  (no se guardó como texto: 9 bytes)\n\nResponse body\n  (vacío)\n"
        val comments = """{"content":{"comment":"imagen: no se incluye en el HAR"},"postData":{"comment":"no se guardó como texto"}}"""
        for (word in listOf("vacío", "ninguno", "imagen", "guardó", "texto", "incluye")) {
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
    fun `secretos cortados, codificados o en varias lineas`() {
        val line = "MIIEvQIBADANBgkqhkiG9w0BAQEFAASC"
        assertEquals("***\nlisto", all.text("-----BEGIN PRIVATE KEY-----\n$line\n$line\nlisto"))
        all.hides("body: %7B%22password%22%3A%22hunter2%22%7D", "hunter2")
        for (rest in listOf("=", "=1", "&a=1", "%2Cx=1")) all.hides("body: %7B%22password%22%3A%22hunter2%22%7D$rest", "hunter2")
        all.hides("a=1&%7B%22password%22%3A%22hunter2%22%7D=&b=2", "hunter2")
        // Como lo deja encodeURI, que no codifica «:», «,», «@» ni «/».
        assertEquals("--> GET https://a.b/s/%7B%22a%22:1,%22password%22:%22***%22%7D", all.hides("--> GET https://a.b/s/%7B%22a%22:1,%22password%22:%22hunter2/x%22%7D", "hunter2"))
        all.hides("%7B%22email%22%3A%22qa@test.com%22%7D", "test.com")
        for (c in "?&=#:/") {
            assertEquals("GET /s/%7B%22password%22:%22***%22%7D?a=1&b=2#x", all.hides("GET /s/%7B%22password%22:%22hun${c}ter2%22%7D?a=1&b=2#x", "ter2"), "$c")
            all.hides("GET /s/%7B%22password%22:%22hun${c}ter2 fin", "ter2")
        }
        // Lo que sigue a un corchete o a una comilla que no cierra es la query: su `%26` es parte del valor.
        for (open in listOf("%5Bdraft", "%7B%22draft", "%5B%22a%22,%22b")) {
            assertEquals("GET /s/$open?password=***&x=1", all.hides("GET /s/$open?password=abc%26b%3Dsecret&x=1", "secret"), open)
        }
        // Se cierre o no, y venga lo que venga alrededor.
        for (open in listOf("", "%5B", "%7B", "%7B%22", "%7B%22a%22:%22", "%7B%22password%22:%22uno", "{%22a%22:", "%5B%7B%22a%22:1%7D,%22")) {
            for (value in listOf("abc%26b%3Dsecret", "abc+secret", "abc%20secret", "abc%22secret", "abc%7Dsecret", "abc%2Bsecret", "abc,secret", "abc%3Fsecret%23secret")) {
                for (rest in listOf("", "&x=1", "&q=%22%7D", "%22%7D", "%7D%5D?t=a%3Db", "#x")) all.hides("GET /s/${open}draft?password=$value$rest fin", "secret")
            }
        }
        // OkHttp codifica las comillas de una query, pero no las llaves.
        assertEquals("GET /s?{%22password%22:%22***%22}", all.hides("GET /s?{%22password%22:%22hunter2%22}", "hunter2"))
        // Ni «|», «^», «`» y «\», tampoco en otro campo; y una comilla escapada no cierra el string.
        for (c in listOf("|", "^", "`", "\\", "\\n", "\\%22")) {
            assertEquals("GET /s?{%22a%22:%22x${c}y%22,%22password%22:%22***%22}", all.hides("GET /s?{%22a%22:%22x${c}y%22,%22password%22:%22hunter2%22}", "hunter2"), c)
            all.hides("GET /s?{%22password%22:%22hun${c}ter2%22} fin", "ter2")
        }
        assertEquals("password := ***", all.hides("password := hunter2", "hunter2"))
        val lines = Redactor(RedactRules.NONE, mapOf("NOTA" to "uno dos\ntres"))
        assertEquals("  ****", lines.text("  uno dos\r\n    tres"))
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
    fun `una variable con una expresion escapada se busca tambien como llega al flow`() {
        val redactor = Redactor(RedactRules.NONE, mapOf("PASSWORD" to "clave\\\${x}secreta"))
        for (text in listOf("clave\\\${x}secreta", "clave\${x}secreta")) {
            assertEquals(1, redactor.leaks("Input text $text").size, text)
            assertEquals("Input text ****", redactor.text("Input text $text"), text)
            assertEquals("""{"text":"****"}""", redactor.text("""{"text":${Json.quote(text)}}"""), text)
        }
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
    fun `un valor que empieza con un parentesis tambien se enmascara y se encuentra`() {
        val text = "I App: password=(S3cr3tVal) listo\nI App: token: (a b) x\nI App: login(password=(S3cr3tVal), user=qa)"

        assertEquals("I App: password=*** listo\nI App: token: *** x\nI App: login(password=***, user=qa)", all.text(text))
        assertEquals(3, all.leaks(text).size)
    }

    @Test
    fun `un valor con parentesis o llaves se enmascara entero, este donde este su clave`() {
        val values = listOf(
            "x, password: (S3cr3tVal)" to "x, password: ***",
            "{password: (S3cr3tVal)}" to "{password: ***}",
            "f(x, password: (S3cr3tVal))" to "f(x, password: ***)",
            "user[password]=(S3cr3tVal)" to "user[password]=***",
            "password=(S3c)r3tVal fin" to "password=*** fin",
            "password=(S3c)r3t(Val)x fin" to "password=*** fin",
            "password=S3(cr)3tVal fin" to "password=*** fin",
            "password=[S3c]r3tVal fin" to "password=*** fin",
            "a=1&password=(S3c)r3tVal&b=2" to "a=1&password=***&b=2",
            // Un paréntesis que no cierra no dice dónde termina el valor: hasta el final de la línea.
            "password=(S3cr3tVal fin\notra" to "password=***\notra",
            "password=( S3cr3tVal" to "password=***",
            "password=(S3c\nr3tVal) fin" to "password=*** fin",
            "password=(\"S3) cr3t Val\") fin" to "password=*** fin",
            "password=(\"S3\\\") cr3t\") fin" to "password=*** fin",
            "password=(\"S3) cr3t Val) fin" to "password=***",
            "\"m\": \"password=(\\\"S3) cr3t\\\") fin\", \"n\": 1" to "\"m\": \"password=*** fin\", \"n\": 1",
            "\"m\": \"password=(S3c r3t\\\\\", \"n\": 1" to "\"m\": \"password=***\", \"n\": 1",
            "\"m\": \"password=(S3c)r3t\", \"n\": \"(1)\"" to "\"m\": \"password=***\", \"n\": \"(1)\"",
            "\"m\": \"password=(S3cr3t\", \"n\": \"a)b\"" to "\"m\": \"password=***\", \"n\": \"a)b\"",
            "document=Document(number=123), user=qa" to "document=***, user=qa",
        )

        for ((text, expected) in values) {
            assertEquals(expected, all.text(text))
            assertEquals(1, all.leaks(text).size, text)
            assertEquals(0, all.leaks(expected).size, expected)
        }
    }

    @Test
    fun `un archivo grande no desborda la pila ni tarda de mas`() {
        // Cada caso, con su límite: uno cuadrático tarda minutos; uno normal, un segundo en una máquina común.
        fun quick(case: String, block: () -> Unit) = assertTimeoutPreemptively(Duration.ofSeconds(20), block, case)

        val html = "<input name=\"password\">\n" + "<div class=\"step\">Tap on \"Entrar\" (x=1, y=[2])</div>\n".repeat(60_000) + "<i>{&quot;token&quot;:&quot;abc&quot;}</i>\n"
        quick("HTML") { assertTrue(all.text(html).endsWith("&quot;***&quot;}</i>\n")) }
        quick("leak scan de un HTML") { assertEquals(emptyList<Finding>(), all.leaks(all.text(html))) }
        quick("JSON") { assertFalse("abc" in all.text("[" + """{"text":"token=abc","bounds":[0,1]},""".repeat(20_000) + "{}]")) }
        quick("atributos sin cerrar") { assertTrue(all.text("<a x='".repeat(100_000) + "<a name=\"b".repeat(50_000)).isNotEmpty()) }
        quick("muchas claves declaradas") {
            val users = (1..12_000).joinToString(",", "[", "]") { """{"id":$it,"email":"qa$it@test.com","phone":"98765$it","document":{"n":$it}}""" }
            assertFalse("@test.com" in all.text(users))
        }
        quick("un dominio sin fin") { assertTrue(all.text("a@" + "b.".repeat(20_000) + "1").isNotEmpty()) }
        quick("miles de niveles") { assertFalse("abc" in all.text("""{"a":""".repeat(10_000) + """{"token":"abc"}""" + "}".repeat(10_000))) }
        // Un valor de 1 MB, codificado o no, con y sin separadores.
        listOf("aB3".repeat(350_000), "a,;b".repeat(250_000), "%41".repeat(350_000), "a=%41,".repeat(150_000), "[".repeat(1_000_000)).forEach { long ->
            quick("un valor de ${long.take(6)}…") {
                assertTrue(all.text("img=$long password=hunter2").endsWith(" password=***"), long.take(12))
                assertTrue(all.leaks("img=$long password=hunter2").isNotEmpty())
            }
        }
        quick("muchos multipart cortados, cada uno con su separador") {
            val parts = (1..12_000).joinToString("\n\n") { "Request body\n  --b$it\n  Content-Disposition: form-data; name=\"password\"\n\n  hunter2" }
            assertFalse("hunter2" in all.text(parts))
        }
        // En logcat no hay líneas en blanco ni cierres: cada búsqueda llegaría al final del archivo.
        quick("multipart en logcat") {
            val fields = ("D OkHttp: Content-Disposition: form-data; name=\"password\"\n" + "D OkHttp: una línea cualquiera de logcat\n".repeat(200)).repeat(1_000)
            assertTrue(all.text(fields).isNotEmpty())
        }
        quick("etiquetas sin cerrar") { assertTrue(all.text("<token>a".repeat(100_000)).isNotEmpty()) }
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

    @Test
    fun `el estado, la duracion y el numero de paso de network-steps no son el valor de una variable`() {
        val redactor = Redactor(RedactRules.DEFAULT, mapOf("COD" to "404", "MS" to "114", "PASO" to "12", "RUTA" to "perfil"))
        val own = "  paso 12 · tapOn \"Guardar\" · +12.0 s · 0.4 s · 1 llamada\n    #3 PUT /v1/pagos → 404 · 114 ms · +114 ms · error\n"

        assertEquals(emptyList<Finding>(), redactor.leaks(own))
        assertEquals(listOf(Finding(1, "variable COD"), Finding(2, "variable RUTA")), redactor.leaks("paso 12 · tapOn \"404\" · +12.0 s\n#3 PUT /v1/perfil → 404"))
    }
}
