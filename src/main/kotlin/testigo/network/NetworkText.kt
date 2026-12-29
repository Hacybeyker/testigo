package testigo.network

import testigo.redact.Redactor
import testigo.util.Json
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * `network.txt`: cada llamada del flow en texto plano, para leerla sin Chrome ni otra herramienta.
 * Los bodies JSON van re-indentados, sin cambiar ningún valor. Una llamada fallida termina con su `curl` ([Curl]).
 * Recibe las transacciones ya sanitizadas.
 */
object NetworkText {
    private val TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    internal const val PENDING = "Seguía en curso al terminar el flow: no hay respuesta que mostrar."
    private const val SEPARATOR = "────────────────────────────────────────────────────────────"

    fun render(
        transactions: List<NetworkTransaction>,
        summary: NetworkSummary,
        /** El que sanitizó [transactions]. */
        redactor: Redactor,
        zone: ZoneId = ZoneId.systemDefault(),
        source: NetworkSource = NetworkSource.CHUCKER,
    ): String = buildString {
        appendLine("${transactions.size} llamadas · ${summary.failed} con error · ${summary.slow} lentas (≥ ${summary.slowMs} ms)" + summary.pendingNote())
        if (summary.hosts.isNotEmpty()) appendLine("Resumen de: ${summary.hosts.joinToString(", ")}")
        appendLine(
            if (redactor.active) {
                "${source.clock} Datos sensibles como *** y valores de las variables de los flows como ****."
            } else {
                "${source.clock} Sin sanitizar: headers y bodies ${source.raw}."
            },
        )
        transactions.forEachIndexed { index, t ->
            appendLine()
            appendLine(SEPARATOR)
            val status = NetworkSummary.label(t.responseCode, t.pending)
            val time = t.requestDate?.let { TIME.format(Instant.ofEpochMilli(it).atZone(zone)) } ?: "--:--:--"
            val flags = listOfNotNull(
                "ERROR".takeIf { t.failed },
                "LENTA".takeIf { (t.durationMs ?: 0) >= summary.slowMs },
            ).joinToString(" ")
            appendLine("#${index + 1}  ${t.method ?: "GET"}  $status  ${t.durationMs?.let { "$it ms" } ?: "-"}  $time  $flags".trimEnd())
            appendLine(t.url.orEmpty())
            t.error?.let { appendLine("Error: $it") }
            if (t.pending) appendLine(PENDING)
            section("Request headers", headers(t.requestHeaders))
            section("Request body", body(t.requestBody, t.requestContentType, t.requestBodyEncoded, image = false))
            section("Response headers", headers(t.responseHeaders))
            section(
                "Response body" + (t.responseContentType?.let { " ($it)" } ?: ""),
                body(t.responseBody, t.responseContentType, t.responseBodyEncoded, t.responseHasImage),
            )
            // Con un body raro, el leak scan puede ver algo en el curl que arriba no: un extra no debe dejar la evidencia no apta.
            if (t.failed || t.pending) Curl.of(t)?.takeIf { !redactor.active || redactor.leaks(it.command).isEmpty() }?.let { curl(it, redactor.active) }
        }
        if (summary.unread.isNotEmpty()) {
            appendLine()
            appendLine(SEPARATOR)
            summary.unread.forEach { appendLine("Sin leer: ${it.connections} ${if (it.connections == 1L) "conexión" else "conexiones"} a ${it.host} · ${it.reason}") }
        }
    }.trimEnd() + "\n"

    private fun StringBuilder.section(title: String, lines: List<String>) {
        appendLine()
        appendLine(title)
        lines.forEach { appendLine("  $it") }
    }

    /** Sin sangría, para copiarlo tal cual: dentro de un body de varias líneas, los espacios serían parte de él. */
    private fun StringBuilder.curl(curl: CurlCommand, redacted: Boolean) {
        val notes = listOfNotNull(
            curl.missing?.let { "falta el body: $it" },
            "cambia cada *** y **** por su valor".takeIf { redacted && Redactor.MASK in curl.command },
        )
        appendLine()
        appendLine("Para repetirla con curl" + if (notes.isEmpty()) "" else notes.joinToString("; ", " (", ")"))
        appendLine(curl.command)
    }

    private fun headers(headers: List<Header>): List<String> =
        if (headers.isEmpty()) listOf("(ninguno registrado)") else headers.map { "${it.name}: ${it.value}" }

    private fun body(text: String?, contentType: String?, encoded: Boolean, image: Boolean): List<String> =
        when {
            image -> listOf("(imagen: no se incluye)")
            encoded -> listOf("(binario: no se guarda como texto)")
            text.isNullOrEmpty() -> listOf("(vacío)")
            else -> {
                val looksJson = contentType?.contains("json", ignoreCase = true) == true || text.trimStart().firstOrNull() in setOf('{', '[')
                ((if (looksJson) Json.prettyPrint(text) else null) ?: text).lines()
            }
        }
}
