package testigo.network

import testigo.util.Json

/** En una app con GraphQL todas las llamadas son `POST /graphql → 200`: lo que las distingue, y lo que falló, va en los bodies. */
internal object GraphQl {
    const val FAILED = "errores de GraphQL"
    private val NAME = Regex("""^\s*(?:query|mutation|subscription)\s+([A-Za-z_]\w*)""")

    /** `GetMovies`; las de un lote, separadas por comas. null si [body] no es una operación, o no tiene nombre. */
    fun operation(body: String?): String? {
        if (body == null || ("\"query\"" !in body && "\"operationName\"" !in body)) return null
        val names = objects(body).mapNotNull { call ->
            (call["operationName"] as? String)?.takeIf { it.isNotBlank() } ?: (call["query"] as? String)?.let { NAME.find(it) }?.groupValues?.get(1)
        }
        return names.distinct().joinToString(", ").ifEmpty { null }
    }

    /** El servidor responde 200 aunque la operación falle: lo dice en `errors`. */
    fun failed(body: String?): Boolean = body != null && "\"errors\"" in body && objects(body).any { (it["errors"] as? List<*>)?.isNotEmpty() == true }

    private fun objects(body: String): List<Map<*, *>> =
        when (val parsed = runCatching { Json.parse(body) }.getOrNull()) {
            is Map<*, *> -> listOf(parsed)
            is List<*> -> parsed.filterIsInstance<Map<*, *>>()
            else -> emptyList()
        }
}
