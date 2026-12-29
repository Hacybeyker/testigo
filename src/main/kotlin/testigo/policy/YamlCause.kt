package testigo.policy

/** Qué hay de malo en un YAML y cómo se corrige. Nunca copia el texto del archivo, como hace el parser: puede traer una clave. */
internal object YamlCause {
    private val DUPLICATE = Regex("Duplicate key '(.+?)'")
    private val BAD_START = Regex("found character '(.)' that cannot start")

    /** [message] es el del parser y [line], la línea del archivo que señala. */
    fun explain(message: String, line: String): String {
        val colon = "mapping values are not allowed" in message
        DUPLICATE.find(message)?.let { return "la clave «${it.groupValues[1]}» está dos veces en el mismo bloque: deja una" }
        BAD_START.find(message)?.let { return "un valor no puede empezar con «${it.groupValues[1]}»: ponlo entre comillas" }
        return when {
            "(TAB)" in message -> "hay un tabulador: en YAML la sangría va con espacios"
            "unknown escape character" in message -> "entre comillas dobles, la \\ es especial: usa comillas simples"
            (colon || "expected ',' or" in message) && hasBareExpression(line) ->
                "pon entre comillas todo el valor que lleva \${…}: sin ellas, YAML toma sus llaves y sus dos puntos como propios"
            colon -> "hay un «:» de más o la sangría no calza con la línea de arriba. Si es parte de un texto, ponlo entre comillas"
            "end of stream" in message || "<stream end>" in message -> "falta cerrar una comilla, una llave o un corchete"
            else -> "revisa la sangría, y que cada comilla, llave y corchete se cierre"
        }
    }

    /** Un `${` fuera de comillas. */
    private fun hasBareExpression(line: String): Boolean {
        val start = line.indexOf("\${")
        return start >= 0 && line.take(start).let { before -> before.count { it == '"' } % 2 == 0 && before.count { it == '\'' } % 2 == 0 }
    }
}
