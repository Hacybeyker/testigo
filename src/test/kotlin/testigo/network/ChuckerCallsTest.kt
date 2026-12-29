package testigo.network

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import testigo.config.NetworkFormat
import testigo.process.CommandResult
import testigo.process.CommandRunner
import testigo.redact.RedactRules
import testigo.redact.Redactor
import testigo.util.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.sql.DriverManager
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.time.Duration

/** Lo que Chucker guarda de verdad, visto en sus versiones 4.x, y no lo que uno supondría: horas viejas, bodies cortados sin aviso y copias a medias. */
class ChuckerCallsTest {

    @TempDir
    lateinit var tmp: Path

    private val device by lazy { tmp.resolve("device").createDirectories() }
    private val db by lazy { device.resolve("chucker.db").also(::create) }

    private fun create(file: Path) = sql(file, SCHEMA)
    private fun sql(file: Path, vararg statements: String) = DriverManager.getConnection("jdbc:sqlite:$file").use { connection ->
        connection.createStatement().use { statement -> statements.forEach(statement::executeUpdate) }
    }

    /** Una fila con las columnas dadas; el resto, como una llamada normal que terminó bien. */
    private fun add(vararg columns: Pair<String, Any?>, file: Path = db) {
        val date = columns.toMap()["requestDate"] as? Long ?: 6_000L
        val row = linkedMapOf<String, Any?>(
            "requestDate" to date, "responseDate" to date + 100, "tookMs" to 100L, "protocol" to "h2", "method" to "GET", "url" to "https://api.acme.com/a",
            "host" to "api.acme.com", "path" to "/a", "requestHeaders" to "[]", "requestPayloadSize" to 0L, "isRequestBodyEncoded" to 0, "responseCode" to 200,
            "responseMessage" to "", "responseHeaders" to "[]", "responsePayloadSize" to 2L, "responseContentType" to "application/json",
            "responseBody" to "{}", "isResponseBodyEncoded" to 0, "graphQlDetected" to 0,
        ) + columns
        DriverManager.getConnection("jdbc:sqlite:$file").use { connection ->
            connection.prepareStatement("INSERT INTO transactions (${row.keys.joinToString()}) VALUES (${row.keys.joinToString { "?" }})").use { insert ->
                row.values.forEachIndexed { index, value -> insert.setObject(index + 1, value) }
                insert.executeUpdate()
            }
        }
    }

    private fun path(value: String) = arrayOf<Pair<String, Any?>>("path" to value, "url" to "https://api.acme.com$value")
    private val unfinished = arrayOf<Pair<String, Any?>>("responseCode" to null, "responseDate" to null, "tookMs" to null, "responseBody" to null, "responsePayloadSize" to null)

    private inner class Device(private val zone: String = "+0000", private val afterCopy: (Int) -> Unit = {}, private val onSleep: (Int) -> Unit = {}) : CommandRunner {
        var copies = 0
        private var sleeps = 0

        override fun run(command: List<String>, timeout: Duration): CommandResult {
            val args = command.drop(3)
            fun ok(text: String) = CommandResult(0, text, "")
            return when {
                "date" in args -> ok(mapOf("+%s%3N" to "1700000005000", "+%z" to zone).getValue(args.last()))
                args.last() == "get-current-user" -> ok("0")
                args.last() == "id" -> ok("uid=10123")
                args.last().endsWith("databases") -> ok(Files.list(device).use { files -> files.map { it.fileName.toString() }.toList() }.joinToString("\n"))
                "stat" in args -> ok(args.filter { "databases/" in it }.map { device.resolve(it.substringAfterLast('/')) to it }.filter { it.first.exists() }
                    .joinToString("\n") { (file, path) -> "${file.fileSize()}:${file.getLastModifiedTime()}:$path" })
                else -> error("no se esperaba: $args")
            }
        }

        fun capture(hosts: List<String> = emptyList(), format: NetworkFormat = NetworkFormat.TXT) = ChuckerCapture(
            Path.of("/adb"), "emulator-1", "com.acme", "auto", hosts, 3_000, keepRaw = false, runner = this, format = format,
            copy = { command, target ->
                val source = device.resolve(command.last().substringAfterLast('/'))
                if (source.exists()) Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)
                afterCopy(++copies)
                source.exists()
            },
            sleep = { onSleep(++sleeps) },
        )
    }

    private val now = 1_700_000_005_000L
    private fun flow(device: Device = Device(), hosts: List<String> = emptyList(), format: NetworkFormat = NetworkFormat.TXT, during: () -> Unit): Pair<NetworkOutcome, String> {
        val capture = device.capture(hosts, format)
        capture.start()
        during()
        val outcome = capture.finish(tmp.resolve("flow").createDirectories(), Redactor.NONE)
        return outcome to (outcome.text?.readText() ?: "")
    }

    @Test
    fun `una llamada con la hora de otra es del flow igual - de la cache de OkHttp, o de un mock que la deja en 0`() {
        add("requestDate" to now - 60_000, *path("/config"))
        val (outcome, text) = flow {
            add("requestDate" to now + 1_000, *path("/uno"))
            add("requestDate" to now - 60_000, *path("/config"))
            add("requestDate" to 0L, "responseDate" to 0L, "tookMs" to 0L, *path("/mock"))
            add("requestDate" to now + 2_000, *path("/dos"))
        }

        assertEquals("4 llamadas · 0 con error · 0 lentas (≥ 3000 ms) · 1 desde la caché", outcome.summary!!.headline())
        assertEquals(listOf("/uno", "/config", "/mock", "/dos"), outcome.calls.map { it.path }, "sin hora propia, en el orden en que se guardaron")
        assertEquals(listOf(false, true, false, false), outcome.calls.map { it.cached })
        assertEquals(listOf(true, false, false, true), outcome.calls.map { it.requestMs != null })
        assertTrue("#2  GET  200  -  --:--:--  CACHÉ\nhttps://api.acme.com/config\n${NetworkText.CACHED}\n" in text, text)
        assertTrue("#3  GET  200  0 ms  --:--:--\n" in text, text)
    }

    @Test
    fun `la segunda respuesta de la cache no es otra llamada al backend, ni otra lenta`() {
        val (outcome, _) = flow { repeat(2) { add("requestDate" to now + 1_000, "responseDate" to now + 5_000, "tookMs" to 4_000L) } }

        assertEquals(listOf(2, 1, 1), outcome.summary!!.let { listOf(it.requests, it.slow, it.cached) })
        assertEquals(1, outcome.summary.endpoints.single().cached)

        sql(db, "DELETE FROM transactions")
        val mocks = flow { repeat(2) { add("requestDate" to now + 9_000, "responseDate" to now + 9_000, "tookMs" to 0L, *path("/mock")) } }.first
        assertEquals(0, mocks.summary!!.cached, "dos respuestas de un mock en el mismo milisegundo")
    }

    @Test
    fun `con clearState la app empieza otra base, y todo lo de esa es del flow`() {
        repeat(3) { add("requestDate" to now - 60_000 + it, *path("/viejo$it")) }
        val (outcome, _) = flow {
            db.deleteExisting()
            create(db)
            add("requestDate" to 0L, *path("/mock"))
            add("requestDate" to now + 10, *path("/nuevo"))
        }
        assertEquals(listOf("/mock", "/nuevo"), outcome.calls.map { it.path })
    }

    @Test
    fun `una llamada del flow anterior que termina durante este no arrastra a las demas`() {
        add("requestDate" to now - 60_000, *path("/viejo"))
        add("requestDate" to now - 1_000, *path("/lento"), *unfinished)
        val (outcome, _) = flow {
            sql(db, "UPDATE transactions SET responseCode = 200, requestDate = requestDate + 3, responseDate = ${now + 50} WHERE id = 2")
            add("requestDate" to now + 10, *path("/nuevo"))
        }
        assertEquals(listOf("/nuevo"), outcome.calls.map { it.path })
    }

    @Test
    fun `si la app escribe mientras se copia, la copia dañada se descarta y se hace otra`() {
        val good by lazy { db.readBytes() }
        val device = Device(afterCopy = { if (it == 2) db.writeBytes(good) })
        val (outcome, _) = flow(device) {
            repeat(40) { add("requestDate" to now + it, *path("/$it"), "responseBody" to "x".repeat(900), "responsePayloadSize" to 900L) }
            good
            // Una página del medio con lo de otra: lo que deja copiar la base y su -wal en dos momentos distintos.
            db.writeBytes(good.copyOf().also { it.copyInto(it, 4096 * 3, 4096 * 5, 4096 * 6) })
        }
        assertNull(outcome.note)
        assertEquals(40, outcome.calls.size)
        assertEquals(3, device.copies, "una al empezar, la dañada y la buena")
    }

    @Test
    fun `si ninguna copia sale sana lo dice, con lo que se pudo leer`() {
        val (outcome, _) = flow {
            repeat(40) { add("requestDate" to now + it, *path("/$it"), "responseBody" to "x".repeat(900), "responsePayloadSize" to 900L) }
            val good = db.readBytes()
            db.writeBytes(good.copyOf().also { it.copyInto(it, 4096 * 3, 4096 * 5, 4096 * 6) })
        }
        assertTrue("no dejó de escribir" in outcome.note!! || "no se pudo leer la base" in outcome.note, outcome.note)
    }

    @Test
    fun `una respuesta que llega justo despues del flow se espera un momento`() {
        var finished = false
        val device = Device(onSleep = {
            if (finished && it >= 3) sql(db, "UPDATE transactions SET responseCode = 200, responseDate = ${now + 4_000}, tookMs = 3000 WHERE responseCode IS NULL")
        })
        val (outcome, _) = flow(device) {
            add("requestDate" to now + 1_000, *path("/lento"), *unfinished)
            finished = true
        }
        assertEquals(listOf(200, false), outcome.calls.single().let { listOf(it.status, it.pending) })
    }

    @Test
    fun `las horas van en la zona del dispositivo, como en logcat`() {
        val (_, text) = flow(Device(zone = "+0900")) { add("requestDate" to now) }
        assertTrue("#1  GET  200  100 ms  07:13:25.000\n" in text, text)
    }

    @Test
    fun `con network hosts mal elegido lo dice, en vez de 0 con error`() {
        val (outcome, text) = flow(hosts = listOf("otra.com")) {
            add("requestDate" to now, "responseCode" to 500)
            add("requestDate" to now + 1, "host" to "cdn.acme.com")
            add("requestDate" to now + 2)
        }
        assertEquals("ninguna llamada fue a network.hosts (otra.com): la app llamó a api.acme.com, cdn.acme.com", outcome.note)
        assertTrue(text.startsWith("3 llamadas · 1 con error · 0 lentas (≥ 3000 ms)\nResumen de otra.com: 0 llamadas · 0 con error"), "se cuentan las que se listan\n$text")

        assertNull(flow(hosts = listOf("acme.com")) { add("requestDate" to now) }.first.note)
    }

    // Bodies

    private fun read(vararg columns: Pair<String, Any?>): NetworkTransaction {
        sql(db, "DELETE FROM transactions")
        add(*columns)
        return ChuckerDatabase.read(db, since = null).single()
    }

    private fun headers(vararg headers: Pair<String, String>) = Json.write(headers.map { mapOf("name" to it.first, "value" to it.second) })

    private fun text(call: NetworkTransaction, redactor: Redactor = Redactor.NONE) =
        NetworkText.render(listOf(call), NetworkSummary.of(listOf(call), emptyList(), 3_000), redactor, java.time.ZoneOffset.UTC)

    @Test
    fun `un body que Chucker corto o no guardo no pasa por completo ni por vacio`() {
        fun response(vararg columns: Pair<String, Any?>) = read(*columns).responseGap
        assertEquals("Chucker guardó 9 de 577791 bytes", response("responseBody" to """{"a":[1,2""", "responsePayloadSize" to 577_791L))
        assertEquals("Chucker no lo guardó: 1900000 bytes", response("responseBody" to null, "responsePayloadSize" to 1_900_000L, "responseContentType" to "image/png"))
        assertEquals("la app leyó 5 de 1000 bytes", response("responseBody" to "hola!", "responsePayloadSize" to 5L, "responseHeaders" to headers("content-length" to "1000")))
        assertEquals("la app leyó 0 de 1000 bytes", response("responseBody" to null, "responsePayloadSize" to 0L, "responseHeaders" to headers("Content-Length" to "1000")))

        assertNull(response("responseBody" to null, "responsePayloadSize" to 0L), "vacío de verdad")
        assertNull(response("responseBody" to "ñandú", "responsePayloadSize" to 7L))
        assertNull(response("responseBody" to "ñandú", "responsePayloadSize" to 5L, "responseContentType" to "text/plain; charset=ISO-8859-1"))
        assertNull(response("responseBody" to "{}", "responsePayloadSize" to 900L, "responseHeaders" to headers("Content-Encoding" to "gzip")), "el tamaño es el comprimido")
        assertNull(response("responseBody" to null, "responsePayloadSize" to 10L, "isResponseBodyEncoded" to 1))
        listOf("HEAD" to 200, "GET" to 304).forEach { (method, code) ->
            assertNull(response("method" to method, "responseCode" to code, "responseBody" to null, "responsePayloadSize" to 0L, "responseHeaders" to headers("Content-Length" to "1000")), method)
        }

        val request = read("method" to "POST", "requestBody" to null, "requestPayloadSize" to 13L)
        assertEquals("Chucker no lo guardó: 13 bytes" to "Chucker no lo guardó: 13 bytes", request.requestGap to Curl.of(request)!!.missing)
        assertEquals("Chucker no lo guardó", read("requestBody" to null, "requestPayloadSize" to -1L).requestGap)

        val cut = read("method" to "POST", "requestBody" to "abc\n\n--- Contenido truncado ---", "requestPayloadSize" to 50L, "responseCode" to 500)
        assertEquals("abc" to "Chucker guardó 3 de 50 bytes", cut.requestBody to cut.requestGap)
        val own = "abc\n\n--- fin ---"
        assertEquals(own to null, read("requestBody" to own, "requestPayloadSize" to own.length.toLong()).let { it.requestBody to it.requestGap }, "así terminaba el de la app")

        assertTrue("Request body\n  abc\n  (Chucker guardó 3 de 50 bytes)\n" in text(cut), text(cut))
        assertTrue("Para repetirla con curl (falta el body: Chucker guardó 3 de 50 bytes)\n" in text(cut), text(cut))
    }

    @Test
    fun `una respuesta que se corto a la mitad es una alerta, aunque diga 200`() {
        val call = read("responseBody" to "hola!", "responsePayloadSize" to 5L, "responseHeaders" to headers("Content-Length" to "1000"))
        val summary = NetworkSummary.of(listOf(call), emptyList(), 3_000)

        assertEquals(listOf("GET 200 (respuesta incompleta) · 100 ms · api.acme.com/a"), summary.alertLines())
        assertEquals(0, summary.failed, "la app también puede haberla dejado de leer")
        assertTrue("INCOMPLETA\n" in text(call), text(call))
        val unread = read("responseBody" to null, "responsePayloadSize" to 0L, "responseHeaders" to headers("Content-Length" to "1000"))
        assertTrue(NetworkSummary.of(listOf(unread), emptyList(), 3_000).alerts.isEmpty(), "una app que no lee el body de un POST es normal")
    }

    @Test
    fun `un multipart con una foto conserva los campos de texto, y el archivo sigue siendo de texto`() {
        val body = "--X\r\nContent-Disposition: form-data; name=\"nombre\"\r\n\r\nÑandú\r\n--X\r\nContent-Disposition: form-data; name=\"foto\"\r\nContent-Type: image/jpeg\r\n\r\n\uFFFD\u0000\u001B\uFFFD\r\n--X--\r\n"
        val form = read("method" to "POST", "requestBody" to body, "requestContentType" to "multipart/form-data; boundary=X", "requestPayloadSize" to 190L)
        val expected = "--X\r\nContent-Disposition: form-data; name=\"nombre\"\r\n\r\nÑandú\r\n--X\r\nContent-Disposition: form-data; name=\"foto\"\r\nContent-Type: image/jpeg\r\n\r\n(binario)\r\n--X--\r\n"
        assertEquals(expected to false, form.requestBody to form.requestBodyEncoded)

        val pdf = read("responseBody" to "%PDF-1.7 texto\u0000\u0001", "responsePayloadSize" to 495L, "responseContentType" to "application/pdf")
        assertEquals(null to true, pdf.responseBody to pdf.responseBodyEncoded)
        assertTrue("(no se guardó como texto: 495 bytes)" in text(pdf), text(pdf))
        listOf(form, pdf).forEach { call -> assertTrue(text(call).none { it.isISOControl() && it !in "\r\n\t" }) }
    }

    @Test
    fun `en Chucker 3 la columna de los bodies binarios dice lo contrario`() {
        val old = tmp.resolve("tres.db")
        sql(old, SCHEMA.replace("`isRequestBodyEncoded`", "`isRequestBodyPlainText`").replace("`isResponseBodyEncoded`", "`isResponseBodyPlainText`"))
        sql(old, "INSERT INTO transactions (requestDate, url, isRequestBodyPlainText, isResponseBodyPlainText, graphQlDetected) VALUES (1, 'https://a.com/', 1, 0, 0)")
        assertEquals(false to true, ChuckerDatabase.read(old, null).single().let { it.requestBodyEncoded to it.responseBodyEncoded })
    }

    @Test
    fun `un header que la app oculto en Chucker se avisa junto al curl`() {
        val call = read("requestHeaders" to headers("X-Secreto" to "**", "Accept" to "a"), "responseCode" to 401)
        assertEquals(listOf("X-Secreto"), Curl.of(call)!!.hidden)
        assertTrue("Para repetirla con curl (Chucker ocultó X-Secreto: escribe su valor en lugar de **)\n" in text(call), text(call))
    }

    @Test
    fun `una llamada que la app cancelo no es un error del backend`() {
        listOf("java.io.IOException: Canceled", "java.net.SocketException: Socket closed", NetworkTransaction.APP_LEFT).forEach { error ->
            val call = read(*unfinished, "error" to error)
            val summary = NetworkSummary.of(listOf(call), emptyList(), 3_000)
            assertEquals(listOf(0, 1, 0), listOf(summary.failed, summary.cancelled, summary.pending), error)
            assertEquals(listOf("GET cancelada por la app · api.acme.com/a"), summary.alertLines())
            assertTrue(summary.headline().endsWith(" · 1 cancelada por la app"))
        }
        listOf("java.net.SocketTimeoutException: timeout", "java.net.SocketException: Connection reset", "java.io.IOException: unexpected end of stream").forEach { error ->
            assertTrue(read(*unfinished, "error" to error).failed, error)
        }
    }

    @Test
    fun `en GraphQL cada operacion es un endpoint, y un 200 con errors es un error`() {
        val movies = read("method" to "POST", *path("/graphql"), "requestBody" to """{"operationName":"GetMovies","query":"query GetMovies { a }"}""", "requestPayloadSize" to 60L)
        val login = movies.copy(
            id = 2, graphQlOperationName = GraphQl.operation("""{"query":"mutation Login(${'$'}a: Int) { b }"}"""),
            graphQlErrors = GraphQl.failed("""{"data":null,"errors":[{"message":"no"}]}"""),
        )
        val summary = NetworkSummary.of(listOf(movies, login), emptyList(), 3_000)

        assertEquals(listOf("Login" to 1, "GetMovies" to 0), summary.endpoints.map { it.operation to it.failed })
        assertEquals(listOf("POST 200 (errores de GraphQL) · 100 ms · api.acme.com/graphql (Login)"), summary.alertLines())
        assertTrue("\nOperación: GetMovies\n" in text(movies), text(movies))
        assertTrue("ERROR\nhttps://api.acme.com/graphql\nOperación: Login\nError: errores de GraphQL, en el body de la respuesta\n" in text(login), text(login))

        assertNull(GraphQl.operation("""{"query":"zapatos"}"""), "un buscador cualquiera")
        assertNull(GraphQl.operation("""[1,{"operationName":""}]"""))
        assertEquals("A, B", GraphQl.operation("""[{"operationName":"A"},{"operationName":"B"}]"""))
        assertFalse(GraphQl.failed("""{"errors":[]}"""))
    }

    @Test
    fun `el HAR lleva cookies, el tamaño descomprimido, la caché y lo que falta`() {
        val call = read(
            "requestHeaders" to headers("Cookie" to "a=1; b=x=y"),
            "responseHeaders" to headers("Set-Cookie" to "sid=9; Path=/; HttpOnly", "Set-Cookie" to "***", "Content-Encoding" to "gzip"),
            "responseBody" to "ñ".repeat(100), "responsePayloadSize" to 23L,
        )
        val cached = call.copy(cached = true, requestDate = null, responseGap = "Chucker guardó 1 de 2 bytes", serverIp = "192.0.2.1", error = "timeout")
        val entries = (Har.build(listOf(call, cached), "1")["log"] as Map<*, *>)["entries"] as List<*>
        fun side(index: Int, name: String) = (entries[index] as Map<*, *>)[name] as Map<*, *>

        assertEquals(listOf(mapOf("name" to "a", "value" to "1"), mapOf("name" to "b", "value" to "x=y")), side(0, "request")["cookies"])
        assertEquals(listOf(mapOf("name" to "sid", "value" to "9", "path" to "/", "httpOnly" to true, "secure" to false)), side(0, "response")["cookies"])
        assertEquals(200, (side(0, "response")["content"] as Map<*, *>)["size"])
        assertEquals(listOf(23L, 0L), listOf(side(0, "response")["bodySize"], side(0, "request")["bodySize"]))
        val second = entries[1] as Map<*, *>
        assertEquals(listOf("disk", "192.0.2.1", Har.NO_TIME, (entries[0] as Map<*, *>)["startedDateTime"]), listOf("_fromCache", "serverIPAddress", "comment", "startedDateTime").map { second[it] })
        assertEquals("Chucker guardó 1 de 2 bytes", (side(1, "response")["content"] as Map<*, *>)["comment"])
        assertEquals(listOf(null, "timeout"), listOf(side(0, "response")["_error"], side(1, "response")["_error"]), "ahí lo busca Chrome DevTools")
    }

    @Test
    fun `nada de lo que testigo escribe por su cuenta se confunde con el valor de una variable`() {
        val gaps = listOf(
            BodyGap.lost(null), BodyGap.lost(1), BodyGap.lost(9), BodyGap.cut("Chucker", 3, 50), BodyGap.cut("testigo", 250_000, null), BodyGap.unread(5, 1000),
            BodyGap.compressed("br"), BodyGap.compressed("raro"), "${BodyGap.cut("Chucker", 3, 50)}; ${BodyGap.unread(5, 1000)}",
        )
        val base = read("method" to "POST", "responseCode" to 500)
        val calls = gaps.map { base.copy(requestGap = it, responseGap = it, requestBody = null, responseBody = null) } + listOf(
            base.copy(responseBodyEncoded = true, requestBodyEncoded = true, requestPayloadSize = 9), base.copy(responseHasImage = true), base.copy(incomplete = true),
            base.copy(cached = true, requestDate = null), base.copy(responseCode = null), base.copy(responseCode = 200, graphQlErrors = true),
            base.copy(responseCode = null, error = "java.io.IOException: Canceled"), base.copy(requestHeaders = listOf(Header("X-S", "**"))),
        )
        val summary = NetworkSummary.of(calls, listOf("acme.com"), 3_000)
        val own = calls.map { NetworkText.render(listOf(it), summary, Redactor.NONE, java.time.ZoneOffset.UTC) }
        // De la app son la URL, el tipo de contenido y la línea del error; todo lo demás lo escribió testigo.
        val words = own.flatMap { it.lines() }.filterNot { it.startsWith("https://") || it.startsWith("Error: java") || it.startsWith("  '") }
            .flatMap { it.split(Regex("[^\\p{L}\\p{N}]+")) }.filter { it.length > 3 }.distinct() - setOf("acme", "api", "json", "application", "Content", "Type") // y el `-H 'Content-Type:'` del curl, que solo se escribe si no parece una fuga
        val redactor = Redactor(RedactRules.NONE, words.withIndex().associate { "V${it.index}" to it.value })

        own.forEach { text -> assertEquals(emptyList<Any>(), redactor.leaks(text).map { text.lines()[it.line - 1] to it.rule }) }
        val redacted = calls.map { it.redacted(redactor) }
        listOf(Har.build(redacted, testigo.BuildInfo.VERSION), summary.toJson()).forEach { json -> assertEquals(emptyList<Any>(), redactor.leaks(Json.write(json)).map { it.rule }) }
    }

    private companion object {
        const val SCHEMA = """CREATE TABLE `transactions` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            `requestDate` INTEGER, `responseDate` INTEGER, `tookMs` INTEGER, `protocol` TEXT, `method` TEXT, `url` TEXT,
            `host` TEXT, `path` TEXT, `scheme` TEXT, `requestPayloadSize` INTEGER, `requestContentType` TEXT, `requestHeaders` TEXT,
            `requestHeadersSize` INTEGER, `requestBody` TEXT, `isRequestBodyEncoded` INTEGER NOT NULL, `responseCode` INTEGER, `responseMessage` TEXT,
            `error` TEXT, `responsePayloadSize` INTEGER, `responseContentType` TEXT, `responseHeaders` TEXT,
            `responseHeadersSize` INTEGER, `responseBody` TEXT, `isResponseBodyEncoded` INTEGER NOT NULL,
            `responseImageData` BLOB, `graphQlDetected` INTEGER NOT NULL, `graphQlOperationName` TEXT, `hostIp` TEXT)"""
    }
}
