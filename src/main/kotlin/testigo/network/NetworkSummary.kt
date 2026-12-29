package testigo.network

/**
 * Resumen de la red de un flow: una fila por endpoint (método, host y path sin query) y las alertas, en el orden
 * en que ocurrieron. Solo entran los [hosts] del backend; vacío, todos.
 */
data class NetworkSummary(
    val requests: Int,
    val failed: Int,
    val slow: Int,
    val slowMs: Long,
    val hosts: List<String>,
    val endpoints: List<Endpoint>,
    val alerts: List<Alert> = emptyList(),
    /** Las que seguían en curso cuando terminó el flow. */
    val pending: Int = 0,
    /** Con el proxy: a dónde llamó la app sin que se pudiera leer. */
    val unread: List<UnreadHost> = emptyList(),
    /** Las que la app dejó a medias. */
    val cancelled: Int = 0,
    /** Las que respondió la caché de la app, sin salir a la red. */
    val cached: Int = 0,
) {
    /** Una llamada con error (status ≥ 400, error de red o de GraphQL), lenta, cancelada, cortada o sin terminar. Path sin query. */
    data class Alert(
        val method: String,
        val host: String,
        val path: String,
        /** null: sin respuesta o sin terminar. */
        val status: Int?,
        val durationMs: Long?,
        val error: Boolean,
        val slow: Boolean,
        /** Por qué falló, si no lo dice el status: una excepción, como `UnknownHostException`, o [GraphQl.FAILED]. */
        val errorType: String? = null,
        val pending: Boolean = false,
        val cancelled: Boolean = false,
        /** La respuesta se cortó a la mitad. */
        val incomplete: Boolean = false,
        /** El nombre de la operación de GraphQL. */
        val operation: String? = null,
    ) {
        /** `500`, `200 (errores de GraphQL)`, `sin respuesta (UnknownHostException)`, `cancelada por la app`, `sin terminar` */
        val statusLabel: String get() {
            val detail = when {
                cancelled -> CANCELLED.takeIf { status != null }
                errorType != null -> errorType
                incomplete -> "respuesta incompleta"
                else -> null
            }
            return label(status, pending, cancelled) + detail?.let { " ($it)" }.orEmpty()
        }

        /** Lo único que tiene es que tardó. */
        val onlySlow: Boolean get() = slow && !error && !pending && !cancelled && !incomplete

        /** `/graphql (GetMovies)` */
        val endpoint: String get() = path.ifEmpty { "/" } + operation?.let { " ($it)" }.orEmpty()
    }

    /**
     * Las alertas para la consola, agrupadas por método, status y endpoint en el orden en que aparecieron:
     * `GET sin respuesta (UnknownHostException) · api.themoviedb.org/3/discover/movie ×5`.
     */
    fun alertLines(): List<String> =
        alerts.groupBy { Triple(it.method, it.statusLabel, it.host + it.endpoint) }.map { (key, calls) ->
            val maxMs = calls.mapNotNull { it.durationMs }.maxOrNull()
            listOfNotNull("${key.first} ${key.second}", maxMs?.let { "$it ms" }, key.third).joinToString(" · ") +
                if (calls.size > 1) " ×${calls.size}" else ""
        }

    /** `12 llamadas · 1 con error · 0 lentas (≥ 3000 ms)` y, si las hay, `2 sin terminar`, `1 cancelada por la app` y `3 desde la caché`. */
    fun headline(): String = listOfNotNull(
        if (requests == 1) "1 llamada" else "$requests llamadas",
        "$failed con error",
        "$slow ${if (slow == 1) "lenta" else "lentas"} (≥ $slowMs ms)",
        "$pending sin terminar".takeIf { pending > 0 },
        (if (cancelled == 1) "1 $CANCELLED" else "$cancelled canceladas por la app").takeIf { cancelled > 0 },
        "$cached desde la caché".takeIf { cached > 0 },
    ).joinToString(" · ")

    data class Endpoint(
        val method: String,
        val host: String,
        val path: String,
        val count: Int,
        val statuses: Map<String, Int>,
        val failed: Int,
        val slow: Int,
        val maxMs: Long?,
        val avgMs: Long?,
        val operation: String? = null,
        val cached: Int = 0,
    )

    fun toJson(): Map<String, Any?> = mapOf(
        "requests" to requests,
        "failed" to failed,
        "slow" to slow,
        "pending" to pending,
        "cancelled" to cancelled,
        "cached" to cached,
        "slow_ms" to slowMs,
        "hosts" to hosts,
        "endpoints" to endpoints.map {
            mapOf(
                "method" to it.method,
                "host" to it.host,
                "path" to it.path,
                "operation" to it.operation,
                "count" to it.count,
                "statuses" to it.statuses,
                "failed" to it.failed,
                "slow" to it.slow,
                "cached" to it.cached,
                "max_ms" to it.maxMs,
                "avg_ms" to it.avgMs,
            )
        },
        "alerts" to alerts.map {
            mapOf(
                "method" to it.method,
                "host" to it.host,
                "path" to it.path,
                "operation" to it.operation,
                "status" to it.status,
                "duration_ms" to it.durationMs,
                "error" to it.error,
                "slow" to it.slow,
                "error_type" to it.errorType,
                "pending" to it.pending,
                "cancelled" to it.cancelled,
                "incomplete" to it.incomplete,
            )
        },
        "unread" to unread.map { mapOf("host" to it.host, "connections" to it.connections, "reason" to it.reason) },
    )

    companion object {
        private const val CANCELLED = "cancelada por la app"

        /** El status o, sin él, si la llamada falló, si la app la canceló o si el flow terminó antes que ella. */
        internal fun label(status: Int?, pending: Boolean, cancelled: Boolean = false): String = when {
            status != null -> status.toString()
            cancelled -> CANCELLED
            pending -> "sin terminar"
            else -> "sin respuesta"
        }

        /** `java.net.UnknownHostException: Unable to resolve host…` → `UnknownHostException`. Nunca el mensaje. */
        internal fun exceptionName(error: String): String? =
            error.substringBefore(':').trim().substringAfterLast('.').takeIf { it.isNotEmpty() && it.length <= 80 && ' ' !in it }

        /**
         * Con [hosts] vacío entran todas las llamadas; si no, solo las de esos dominios y sus subdominios.
         * Falla: error de red o status ≥ 400. Lenta: dura [slowMs] o más.
         */
        fun of(transactions: List<NetworkTransaction>, hosts: List<String>, slowMs: Long): NetworkSummary {
            val filter = HostFilter(hosts)
            val selected = transactions.filter { filter.accepts(it.host) }
            val endpoints = selected
                .groupBy { listOf(it.method ?: "GET", it.host.orEmpty(), (it.path ?: "").substringBefore('?'), it.graphQlOperationName) }
                .map { (key, calls) ->
                    val durations = calls.mapNotNull { it.durationMs }
                    NetworkSummary.Endpoint(
                        method = key[0].orEmpty(),
                        host = key[1].orEmpty(),
                        path = key[2].orEmpty(),
                        operation = key[3],
                        count = calls.size,
                        statuses = calls.groupingBy { label(it.responseCode, it.pending, it.cancelled) }.eachCount().toSortedMap(),
                        failed = calls.count { it.failed },
                        slow = calls.count { (it.durationMs ?: 0) >= slowMs },
                        maxMs = durations.maxOrNull(),
                        avgMs = durations.takeIf { it.isNotEmpty() }?.average()?.toLong(),
                        cached = calls.count { it.cached },
                    )
                }
                .sortedWith(compareByDescending<Endpoint> { it.failed }.thenByDescending { it.count })
            return NetworkSummary(
                requests = selected.size,
                failed = selected.count { it.failed },
                slow = selected.count { (it.durationMs ?: 0) >= slowMs },
                slowMs = slowMs,
                hosts = hosts,
                endpoints = endpoints,
                pending = selected.count { it.pending },
                cancelled = selected.count { it.cancelled },
                cached = selected.count { it.cached },
                alerts = selected
                    .filter { it.failed || it.pending || it.cancelled || it.incomplete || (it.durationMs ?: 0) >= slowMs }
                    .map {
                        Alert(
                            method = it.method ?: "GET",
                            host = it.host.orEmpty(),
                            path = (it.path ?: "").substringBefore('?'),
                            status = it.responseCode,
                            durationMs = it.durationMs,
                            error = it.failed,
                            slow = (it.durationMs ?: 0) >= slowMs,
                            errorType = if (it.cancelled) null else it.error?.let(::exceptionName) ?: GraphQl.FAILED.takeIf { _ -> it.graphQlErrors && (it.responseCode ?: 0) < 400 },
                            pending = it.pending,
                            cancelled = it.cancelled,
                            incomplete = it.incomplete,
                            operation = it.graphQlOperationName,
                        )
                    },
            )
        }
    }
}
