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
) {
    /** Una llamada con error (status ≥ 400 o error de red), lenta o sin terminar. Path sin query. */
    data class Alert(
        val method: String,
        val host: String,
        val path: String,
        /** null: sin respuesta o sin terminar. */
        val status: Int?,
        val durationMs: Long?,
        val error: Boolean,
        val slow: Boolean,
        /** Sin respuesta: la excepción que guardó Chucker, como `UnknownHostException` o `SocketTimeoutException`. */
        val errorType: String? = null,
        val pending: Boolean = false,
    ) {
        /** `500`, `sin respuesta (UnknownHostException)`, `sin terminar` */
        val statusLabel: String get() = label(status, pending) + (errorType?.takeIf { status == null }?.let { " ($it)" } ?: "")
    }

    /**
     * Las alertas para la consola, agrupadas por método, status y endpoint en el orden en que aparecieron:
     * `GET sin respuesta (UnknownHostException) · api.themoviedb.org/3/discover/movie ×5`.
     */
    fun alertLines(): List<String> =
        alerts.groupBy { Triple(it.method, it.statusLabel, it.host + it.path) }.map { (key, calls) ->
            val maxMs = calls.mapNotNull { it.durationMs }.maxOrNull()
            listOfNotNull("${key.first} ${key.second}", maxMs?.let { "$it ms" }, key.third).joinToString(" · ") +
                if (calls.size > 1) " ×${calls.size}" else ""
        }

    /** ` · 2 sin terminar`, solo si las hay. */
    fun pendingNote(): String = if (pending > 0) " · $pending sin terminar" else ""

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
    )

    fun toJson(): Map<String, Any?> = mapOf(
        "requests" to requests,
        "failed" to failed,
        "slow" to slow,
        "pending" to pending,
        "slow_ms" to slowMs,
        "hosts" to hosts,
        "endpoints" to endpoints.map {
            mapOf(
                "method" to it.method,
                "host" to it.host,
                "path" to it.path,
                "count" to it.count,
                "statuses" to it.statuses,
                "failed" to it.failed,
                "slow" to it.slow,
                "max_ms" to it.maxMs,
                "avg_ms" to it.avgMs,
            )
        },
        "alerts" to alerts.map {
            mapOf(
                "method" to it.method,
                "host" to it.host,
                "path" to it.path,
                "status" to it.status,
                "duration_ms" to it.durationMs,
                "error" to it.error,
                "slow" to it.slow,
                "error_type" to it.errorType,
                "pending" to it.pending,
            )
        },
        "unread" to unread.map { mapOf("host" to it.host, "connections" to it.connections, "reason" to it.reason) },
    )

    companion object {
        /** El status o, sin él, si la llamada falló o si el flow terminó antes que ella. */
        internal fun label(status: Int?, pending: Boolean): String = status?.toString() ?: if (pending) "sin terminar" else "sin respuesta"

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
                .groupBy { Triple(it.method ?: "GET", it.host.orEmpty(), (it.path ?: "").substringBefore('?')) }
                .map { (key, calls) ->
                    val durations = calls.mapNotNull { it.durationMs }
                    NetworkSummary.Endpoint(
                        method = key.first,
                        host = key.second,
                        path = key.third,
                        count = calls.size,
                        statuses = calls.groupingBy { label(it.responseCode, it.pending) }.eachCount().toSortedMap(),
                        failed = calls.count { it.failed },
                        slow = calls.count { (it.durationMs ?: 0) >= slowMs },
                        maxMs = durations.maxOrNull(),
                        avgMs = durations.takeIf { it.isNotEmpty() }?.average()?.toLong(),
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
                alerts = selected
                    .filter { it.failed || it.pending || (it.durationMs ?: 0) >= slowMs }
                    .map {
                        Alert(
                            method = it.method ?: "GET",
                            host = it.host.orEmpty(),
                            path = (it.path ?: "").substringBefore('?'),
                            status = it.responseCode,
                            durationMs = it.durationMs,
                            error = it.failed,
                            slow = (it.durationMs ?: 0) >= slowMs,
                            errorType = it.error?.let(::exceptionName),
                            pending = it.pending,
                        )
                    },
            )
        }
    }
}
