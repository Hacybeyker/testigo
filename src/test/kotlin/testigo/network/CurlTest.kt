package testigo.network

import testigo.redact.RedactRules
import testigo.redact.Redactor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

class CurlTest {
    @TempDir
    lateinit var tmp: Path

    private fun call(
        method: String? = "POST",
        url: String? = "https://api.qa.example.com/login",
        headers: List<Header> = emptyList(),
        contentType: String? = "application/json",
        body: String? = """{"user":"qa"}""",
        encoded: Boolean = false,
        code: Int? = 500,
    ) = NetworkTransaction(
        id = 1, requestDate = 6_000, responseDate = 6_100, tookMs = 100, protocol = "h2", method = method, url = url,
        host = "api.qa.example.com", path = "/login", requestHeaders = headers, requestHeadersSize = null, requestContentType = contentType,
        requestBody = body, requestBodyEncoded = encoded, requestPayloadSize = null, responseCode = code, responseMessage = null, error = null,
        responseHeaders = emptyList(), responseHeadersSize = null, responseContentType = null, responseBody = null, responseBodyEncoded = false,
        responsePayloadSize = null, responseHasImage = false, graphQlOperationName = null,
    )

    private fun text(vararg calls: NetworkTransaction, redactor: Redactor = Redactor.NONE): String {
        val redacted = calls.map { it.redacted(redactor) }
        return NetworkText.render(redacted, NetworkSummary.of(redacted, emptyList(), 3_000), redactor, ZoneOffset.UTC)
    }

    /** Lo que recibe `curl` cuando se pega [command] en [shell]. */
    private fun arguments(shell: String, command: String): List<String> {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        bin.resolve("curl").apply { writeText("#!/bin/sh\nprintf '%s\\0' \"\$@\"\n") }.toFile().setExecutable(true)
        val process = ProcessBuilder(shell, "-c", command).directory(tmp.resolve("vacia").createDirectories().toFile()).redirectErrorStream(true)
            .also { it.environment()["PATH"] = "$bin:/usr/bin:/bin" }.start()
        val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
        assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        assertEquals(0, process.exitValue(), output)
        return output.split('\u0000').dropLast(1)
    }

    private val shells = listOf("/bin/sh", "/bin/bash", "/bin/dash", "/bin/zsh").filter { Files.isExecutable(Path.of(it)) }

    @Test
    fun `una llamada fallida trae su curl, y una que respondio bien no`() {
        val text = text(call(headers = listOf(Header("Authorization", "Bearer abc"))), call(code = 200))

        assertTrue(
            """

            Para repetirla con curl
            curl -X POST \
              'https://api.qa.example.com/login' \
              -H 'Authorization: Bearer abc' \
              -H 'Content-Type: application/json' \
              -d '{"user":"qa"}'

            ───
            """.trimIndent() in text,
            text,
        )
        assertEquals(1, Regex("(?m)^curl ").findAll(text).count(), text)
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `pegado en cualquier terminal, cada argumento llega intacto y nada se ejecuta`() {
        val evil = "O'Brien \$(touch hecho) `touch hecho` \$HOME \\n \"x\" !! ; touch hecho & * ~ #ñ😀"
        val curl = Curl.of(
            call(
                url = "https://api.qa.example.com/a?n='\$(touch hecho)'",
                headers = listOf(Header("X-Nota", evil), Header("X-Vacio", "")),
                body = "{\n  \"nota\": \"$evil\"\n}",
            ),
        )!!

        shells.forEach { shell ->
            assertEquals(
                listOf(
                    "-X", "POST", "https://api.qa.example.com/a?n=%27\$(touch%20hecho)%27",
                    "-H", "X-Nota: $evil", "-H", "X-Vacio;", "-H", "Content-Type: application/json", "-d", "{\n  \"nota\": \"$evil\"\n}",
                ),
                arguments(shell, curl.command),
                shell,
            )
        }
        assertFalse(Files.exists(tmp.resolve("vacia/hecho")))
        assertTrue(shells.isNotEmpty())
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `manda lo mismo que la app - el metodo, el tipo del body y sin los headers que calcula curl`() {
        fun args(call: NetworkTransaction) = arguments("/bin/sh", Curl.of(call)!!.command)
        val url = "https://api.qa.example.com/login"

        assertEquals(listOf(url), args(call("GET", contentType = null, body = null)))
        assertEquals(listOf(url), args(call(null, contentType = null, body = "")))
        assertEquals(listOf("-I", url), args(call("HEAD", contentType = null, body = null)))
        assertEquals(listOf("-X", "DELETE", url), args(call("DELETE", contentType = null, body = null)))
        // Sin esto, curl manda un POST sin Content-Length, o con el tipo de un formulario.
        assertEquals(listOf("-X", "POST", url, "-H", "Content-Type:", "-d", ""), args(call(contentType = null, body = null)))
        assertEquals(listOf("-X", "PUT", url, "-H", "content-type: text/plain", "-d", "a"), args(call("PUT", headers = listOf(Header("content-type", "text/plain")), body = "a")))
        // Un @ al principio le pediría a curl que lea un archivo.
        assertEquals(listOf("-X", "POST", url, "-H", "Content-Type: application/json", "--data-raw", "@/etc/hosts"), args(call(body = "@/etc/hosts")))
        assertEquals(
            listOf("--compressed", url, "-H", "Accept: */*"),
            args(
                call(
                    "GET", contentType = null, body = null,
                    headers = listOf(Header("Host", "api"), Header("Content-Length", "13"), Header("Accept-Encoding", "gzip"), Header("Connection", "close"), Header("Transfer-Encoding", "chunked"), Header("Content-Encoding", "gzip"), Header(":path", "/a"), Header("Accept", "*/*")),
                ),
            ),
        )
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `vuelve a codificar la URL, que Chucker guarda decodificada`() {
        fun url(stored: String) = arguments("/bin/sh", Curl.of(call("GET", url = stored, contentType = null, body = null))!!.command).last()

        // OkHttp lee un + como espacio: si quedó un +, la app mandó %2B. Y si quedó un %, mandó %25.
        assertEquals("https://a.com/movies?q=a%20b&mail=qa%2B1@mail.com&off=10%25&x=%2522", url("https://a.com/movies?q=a b&mail=qa+1@mail.com&off=10%&x=%22"))
        assertEquals("https://a.com/a+b%20c/%C3%B1?q=%C3%B1%F0%9F%98%80", url("https://a.com/a+b c/ñ?q=ñ😀"))
        // Sin codificar, curl los toma como un rango de URLs o la rechaza.
        assertEquals("https://a.com/x?ids%5B%5D=1&q=%7B%22a%22:%221%22%7D&r=%3Ca%7Cb%3E%23", url("https://a.com/x?ids[]=1&q={\"a\":\"1\"}&r=<a|b>#"))
        assertEquals("https://a.com:8443", url("https://a.com:8443"))
        assertEquals("http://[::1]:8080/a?b=***", url("http://[::1]:8080/a?b=***"))
    }

    @Test
    fun `si el body no se puede repetir, lo dice y no lo inventa`() {
        fun missing(call: NetworkTransaction) = Curl.of(call)!!.also { assertFalse(" -d " in it.command || "--data" in it.command, it.command) }.missing

        assertEquals("no se guardó como texto", missing(call(encoded = true, body = null)))
        assertEquals("Chucker guardó 5 de 90 bytes", missing(call(body = "{\"a\":").copy(requestGap = "Chucker guardó 5 de 90 bytes")))
        assertEquals("es muy largo para pegarlo", missing(call(body = "a".repeat(100_001))))
        assertEquals("tiene caracteres que la terminal cambia", missing(call(contentType = "multipart/form-data; boundary=x", body = "--x\r\nContent-Disposition: form-data; name=\"a\"\r\n\r\n1\r\n--x--")))
        assertTrue("Para repetirla con curl (falta el body: no se guardó como texto)" in text(call(encoded = true, body = null)))
        assertNull(Curl.of(call()).let { it!!.missing })
    }

    @Test
    fun `sin URL, o con un metodo o un header que no son de HTTP, no hay curl o no va ese header`() {
        assertNull(Curl.of(call(url = null)))
        assertNull(Curl.of(call(method = "POST'; rm -rf ~; '")))
        assertNull(Curl.of(call(url = "https://a.com/\u001B[2J")))
        assertFalse("X-Raro" in Curl.of(call(headers = listOf(Header("X-Raro", "a\nb"))))!!.command)
        assertFalse("raro" in Curl.of(call(headers = listOf(Header("raro uno", "a"))))!!.command)
    }

    @Test
    fun `con redact sale enmascarado, avisa que hay que completarlo y no es una fuga`() {
        val redactor = Redactor(RedactRules.DEFAULT, mapOf("METODO" to "POST", "HERRAMIENTA" to "curl", "PIN_QA" to "481516"))
        val calls = arrayOf(
            call(
                url = "https://api.qa.example.com/login?token=abc123&u=ana@mail.com&v={\"password\":\"abc\"}",
                headers = listOf(Header("Authorization", "Bearer abc123def456ghi789jkl"), Header("Cookie", "sid='a'; b=c"), Header("X-Pin", "481516")),
                body = """{"password":"O'Brien","email":"ana@mail.com","card":"4111111111111111","nested":"{\"token\":\"abc\"}"}""",
            ),
            call(contentType = "application/x-www-form-urlencoded", body = "user=qa&password=O'Brien%20x&pin=481516"),
            call(contentType = "text/plain", body = "password: abc123\ntoken=abc\nAuthorization: Basic abc"),
            call(contentType = "application/xml", body = "<login><password>abc</password></login>"),
        )

        val text = text(*calls, redactor = redactor)

        assertTrue("Para repetirla con curl (cambia cada *** y **** por su valor)" in text, text)
        assertTrue("  -H 'Authorization: ***' \\\n" in text, text)
        assertTrue("curl -X POST \\\n" in text, text)
        listOf("abc123", "Brien", "481516", "ana@", "ana%40", "4111111111111111").forEach { assertFalse(it in text, "$it en:\n$text") }
        assertEquals(emptyList<Any>(), redactor.leaks(text), text)
        assertTrue(Regex("(?m)^curl ").findAll(text).count() >= 3, text)
    }

    @Test
    fun `si el leak scan no da por limpio un curl, no se escribe - lo demas de la llamada queda`() {
        val withoutBase = Redactor(RedactRules.of(testigo.config.RedactConfig(presets = listOf(testigo.config.RedactPreset.PII))))
        val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJxYSJ9.c2lnbmF0dXJh"

        val text = text(call(headers = listOf(Header("X-Sesion", jwt))), redactor = withoutBase)

        assertFalse("curl" in text, text)
        assertEquals(listOf("jwt"), withoutBase.leaks(text).map { it.rule }, "una sola vez, la del header")
    }
}
