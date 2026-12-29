package testigo.network

import testigo.util.Json
import java.nio.charset.Charset
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.SQLException

/** Columnas de la tabla `transactions` (en minúsculas) y cuántas filas tiene. */
data class ChuckerSchema(val columns: Set<String>, val transactions: Long) {
    /** Las columnas que el runner necesita y esta versión de Chucker no tiene. */
    val missing: List<String> get() = ChuckerDatabase.REQUIRED_COLUMNS.filter { it.lowercase() !in columns }
}

/** Lo que había en la base al empezar el flow: el último id y una fila para saber después si sigue siendo la misma base. */
data class ChuckerBaseline(val lastId: Long, val mark: Mark?) {
    /** [requestDate] null: no se compara. */
    data class Mark(val id: Long, val url: String?, val requestDate: Long?)

    companion object {
        /** Sin base, o vacía: todo lo que aparezca es del flow. */
        val EMPTY = ChuckerBaseline(0, null)
    }
}

/** Lee la copia local de la base de Chucker (con su `-wal` y `-shm` al lado) con sqlite-jdbc. */
object ChuckerDatabase {
    /** Sin estas columnas no hay filtro por flow, método, URL, host, status ni bodies. Chucker 4.x las tiene todas. */
    val REQUIRED_COLUMNS = listOf("requestDate", "method", "url", "host", "path", "responseCode", "requestBody", "responseBody")

    /** El esquema de la base, para `testigo doctor`. null si no tiene la tabla `transactions`. */
    fun inspect(db: Path): ChuckerSchema? = connect(db) { connection ->
        val columns = connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA table_info(transactions)").use { rows ->
                buildSet { while (rows.next()) add(rows.getString("name").lowercase()) }
            }
        }
        if (columns.isEmpty()) null else ChuckerSchema(columns, connection.first("SELECT COUNT(*) FROM transactions") { it.getLong(1) } ?: 0L)
    }

    /** false si la copia salió dañada: se hace mientras la app sigue escribiendo, y la base y su `-wal` se copian uno después del otro. */
    fun healthy(db: Path): Boolean = try {
        connect(db) { connection -> connection.first("PRAGMA quick_check") { it.getString(1) } == "ok" }
    } catch (_: SQLException) {
        false
    }

    /** Lo que ya había en la base, para reconocer después lo que es del flow. */
    fun baseline(db: Path): ChuckerBaseline = connect(db) { connection ->
        val last = connection.first("SELECT MAX(id) FROM transactions") { row -> row.getLong(1).takeUnless { row.wasNull() } } ?: return@connect ChuckerBaseline.EMPTY
        // La fila de una llamada en curso cambia al terminar, y también su fecha: de esa solo sirve la URL.
        val done = connection.first("SELECT id, url, requestDate FROM transactions WHERE responseCode IS NOT NULL OR error IS NOT NULL ORDER BY id DESC LIMIT 1") {
            ChuckerBaseline.Mark(it.getLong(1), it.getString(2), it.getLong(3))
        }
        val open = connection.first("SELECT id, url FROM transactions ORDER BY id DESC LIMIT 1") { ChuckerBaseline.Mark(it.getLong(1), it.getString(2), null) }
        ChuckerBaseline(last, done ?: open)
    }

    /**
     * Las llamadas del flow, en orden: las que salieron desde [since] y las que se guardaron después de [baseline]. La fecha
     * sola no alcanza, porque Chucker anota la de la respuesta: una que sale de la caché de OkHttp trae la hora de la llamada
     * original, y la de un interceptor de mocks queda en 0. Con los dos en null, todas.
     */
    fun read(db: Path, since: Long?, baseline: ChuckerBaseline? = null): List<NetworkTransaction> = connect(db) { connection ->
        val after = when {
            baseline == null -> if (since == null) 0L else null
            baseline.lastId == 0L || !connection.has(baseline.mark) -> 0L // vacía, o la app empezó otra base: todo es del flow
            else -> baseline.lastId
        }
        val repeated = connection.repeated()
        val found = connection.prepareStatement("SELECT * FROM transactions ORDER BY id").use { statement ->
            statement.executeQuery().use { rows ->
                val columns = (1..rows.metaData.columnCount).map { rows.metaData.getColumnName(it).lowercase() }.toSet()
                buildList {
                    while (rows.next()) {
                        val row = Row(rows, columns)
                        val id = row.long("id") ?: 0
                        val date = row.long("requestDate")?.takeIf { it > 0 }
                        if (!((since != null && date != null && date >= since) || (after != null && (after == 0L || id > after)))) continue
                        val old = since != null && date != null && date < since - CACHE_SLACK_MS && row.long("responseCode") != null
                        add(row.toTransaction(cached = id in repeated || old))
                    }
                }
            }
        }
        // Sin hora propia, cada una va detrás de la que se guardó antes.
        var last = 0L
        found.map { call -> (call.requestDate ?: last).also { last = it } to call }.sortedWith(compareBy({ it.first }, { it.second.id })).map { it.second }
    }

    /**
     * Las filas con la misma llamada, la misma hora de salida y la misma de llegada que una anterior: la respuesta salió de la
     * caché. Dos de un interceptor de mocks también pueden coincidir, pero esas no tardan nada.
     */
    private fun Connection.repeated(): Set<Long> {
        val seen = mutableSetOf<List<Any?>>()
        val repeated = mutableSetOf<Long>()
        createStatement().use { statement ->
            statement.executeQuery("SELECT id, method, url, requestDate, responseDate FROM transactions WHERE requestDate > 0 AND responseDate > requestDate ORDER BY id").use { rows ->
                while (rows.next()) {
                    if (!seen.add(listOf(rows.getString(2), rows.getString(3), rows.getLong(4), rows.getLong(5)))) repeated += rows.getLong(1)
                }
            }
        }
        return repeated
    }

    private fun Connection.has(mark: ChuckerBaseline.Mark?): Boolean {
        if (mark == null) return false
        return first("SELECT url, requestDate FROM transactions WHERE id = ${mark.id}") { it.getString(1) == mark.url && (mark.requestDate == null || it.getLong(2) == mark.requestDate) } == true
    }

    private fun <T> connect(db: Path, block: (Connection) -> T): T = DriverManager.getConnection("jdbc:sqlite:${db.toAbsolutePath()}").use(block)

    private fun <T> Connection.first(sql: String, read: (ResultSet) -> T): T? =
        createStatement().use { statement -> statement.executeQuery(sql).use { rows -> if (rows.next()) read(rows) else null } }

    /** Una llamada guardada después de empezar el flow con una hora de tanto antes viene de la caché; menos puede ser de adb. */
    private const val CACHE_SLACK_MS = 5_000L

    /** Lo que Chucker agrega, en el idioma del dispositivo, al final de un request que no guardó entero. */
    private val CUT_MARK = Regex("""\n\n--- [^\n]+ ---\s*$""")

    private class Row(private val rows: ResultSet, private val columns: Set<String>) {
        fun long(name: String): Long? = if (name.lowercase() !in columns) null else rows.getLong(name).takeUnless { rows.wasNull() }
        fun int(name: String): Int? = long(name)?.toInt()
        fun string(name: String): String? = if (name.lowercase() !in columns) null else rows.getString(name)
        fun hasBlob(name: String): Boolean = name.lowercase() in columns && rows.getBytes(name) != null

        /** Chucker 3.x guarda lo contrario: `isRequestBodyPlainText`. */
        private fun encoded(side: String): Boolean = (long("is${side}BodyEncoded") ?: long("is${side}BodyPlainText")?.let { 1 - it } ?: 0L) != 0L

        fun toTransaction(cached: Boolean): NetworkTransaction {
            val requestHeaders = headers(string("requestHeaders"))
            val responseHeaders = headers(string("responseHeaders"))
            val requestType = string("requestContentType")
            val responseType = string("responseContentType")
            val image = hasBlob("responseImageData")
            val sent = Body(string("requestBody"), requestType, encoded("Request"), long("requestPayloadSize"), requestHeaders)
            val received = Body(string("responseBody"), responseType, encoded("Response"), long("responsePayloadSize"), responseHeaders)
            val method = string("method")
            val code = int("responseCode")
            // Un HEAD, un 204 y un 304 anuncian el largo de un body que no mandan.
            val announced = responseHeaders.firstOrNull { it.name.equals("Content-Length", ignoreCase = true) }?.value?.trim()?.toLongOrNull()
                ?.takeUnless { method.equals("HEAD", ignoreCase = true) || code == null || code < 200 || code == 204 || code == 304 }
            val read = long("responsePayloadSize")?.takeIf { announced != null && it in 0..<announced }
            return NetworkTransaction(
                id = long("id") ?: 0,
                requestDate = long("requestDate")?.takeIf { it > 0 && !cached },
                responseDate = long("responseDate")?.takeIf { it > 0 && !cached },
                tookMs = long("tookMs")?.takeUnless { cached },
                protocol = string("protocol"),
                method = method,
                url = string("url"),
                host = string("host"),
                path = string("path"),
                requestHeaders = requestHeaders,
                requestHeadersSize = long("requestHeadersSize"),
                requestContentType = requestType,
                requestBody = sent.text,
                requestBodyEncoded = sent.binary,
                requestPayloadSize = long("requestPayloadSize"),
                responseCode = code,
                responseMessage = string("responseMessage"),
                error = string("error"),
                responseHeaders = responseHeaders,
                responseHeadersSize = long("responseHeadersSize"),
                responseContentType = responseType,
                responseBody = received.text,
                responseBodyEncoded = received.binary,
                responsePayloadSize = long("responsePayloadSize"),
                responseHasImage = image,
                graphQlOperationName = string("graphQlOperationName") ?: GraphQl.operation(sent.text),
                requestGap = sent.gap,
                responseGap = listOfNotNull(received.gap.takeUnless { image }, if (read != null && announced != null) BodyGap.unread(read, announced) else null).joinToString("; ").ifEmpty { null },
                incomplete = read != null && read > 0,
                cached = cached,
                serverIp = string("hostIp"),
                graphQlErrors = GraphQl.operation(sent.text) != null && GraphQl.failed(received.text),
            )
        }
    }

    /** Un body de Chucker. [gap]: lo que le falta. Chucker solo avisa cuando corta un request; una respuesta la corta callado. */
    private class Body(raw: String?, contentType: String?, encoded: Boolean, size: Long?, headers: List<Header>) {
        val gap: String?
        val text: String?
        val binary: Boolean

        init {
            val compressed = headers.any { it.name.equals("Content-Encoding", ignoreCase = true) && it.value.isNotBlank() && !it.value.equals("identity", ignoreCase = true) }
            val mark = raw?.let { CUT_MARK.find(it) }
            // El body de la app también puede terminar así: entonces mide justo lo que se mandó.
            val marked = mark != null && (compressed || size == null || size < 0 || size != bytes(raw, contentType))
            val kept = if (marked && raw != null && mark != null) raw.substring(0, mark.range.first) else raw
            gap = when {
                encoded -> null
                kept == null -> if (size == null || size == 0L) null else BodyGap.lost(size.takeIf { it > 0 })
                else -> {
                    val stored = bytes(kept, contentType)
                    when {
                        !compressed && size != null && stored < size -> BodyGap.cut("Chucker", stored, size)
                        marked -> BodyGap.cut("Chucker", stored, null)
                        else -> null
                    }
                }
            }
            val readable = if (encoded) ReadableBody(null, binary = true) else ReadableBody.of(kept, contentType)
            text = readable.text
            binary = readable.binary
        }

        private fun bytes(text: String, contentType: String?): Long {
            val charset = contentType?.let { CHARSET.find(it) }?.let { runCatching { Charset.forName(it.groupValues[1]) }.getOrNull() }
            return text.toByteArray(charset?.takeIf { it.canEncode() } ?: Charsets.UTF_8).size.toLong()
        }
    }

    private val CHARSET = Regex("""charset\s*=\s*"?([\w.:-]+)""", RegexOption.IGNORE_CASE)

    /** Chucker guarda los headers como JSON: `[{"name": "...", "value": "..."}]`. */
    internal fun headers(json: String?): List<Header> {
        if (json.isNullOrBlank()) return emptyList()
        val parsed = runCatching { Json.parse(json) }.getOrNull() as? List<*> ?: return emptyList()
        return parsed.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            val name = map["name"] as? String ?: return@mapNotNull null
            Header(name, map["value"]?.toString().orEmpty())
        }
    }
}
