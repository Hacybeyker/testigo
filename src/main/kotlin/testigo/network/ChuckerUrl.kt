package testigo.network

/**
 * La URL de una llamada tal como la guarda Chucker: decodificada. Escrita tal cual, un cliente HTTP la rechazaría o mandaría
 * otra cosa. OkHttp lee un `+` de la query como espacio, así que uno que quedó era `%2B`, y un `%` era `%25`. Lo único que no
 * se puede saber es si un `&`, un `=` o un `/` era parte de un valor.
 */
internal object ChuckerUrl {
    /** Desde `://` hasta la ruta: el host no se codifica. */
    private val ORIGIN = Regex("""^[^:/?]+://[^/?]+""")
    private const val PATH_ENCODED = " \"<>^`{}|\\#%[]"
    private const val QUERY_ENCODED = "$PATH_ENCODED'+"

    /** Codificada otra vez, como salió de la app. */
    fun encoded(url: String): String {
        val origin = ORIGIN.find(url)?.value.orEmpty()
        val path = url.removePrefix(origin).substringBefore('?')
        val query = url.removePrefix(origin).substringAfter('?', "")
        return origin + percent(path, PATH_ENCODED) + if (query.isEmpty()) "" else "?" + percent(query, QUERY_ENCODED)
    }

    /** Los parámetros de la query, en orden. Ya vienen decodificados: hacerlo otra vez cambiaría un `+` o un `%`. */
    fun parameters(url: String): List<Pair<String, String>> =
        url.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.map { it.substringBefore('=') to it.substringAfter('=', "") }

    private fun percent(text: String, encoded: String): String = buildString {
        text.toByteArray().forEach { byte ->
            val char = (byte.toInt() and 0xFF).toChar()
            if (char.code <= 0x20 || char.code > 0x7E || char in encoded) append("%%%02X".format(char.code)) else append(char)
        }
    }
}
