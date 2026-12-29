package testigo.network

/** Un body como texto, o marcado como binario si no se puede leer. */
internal class ReadableBody(val text: String?, val binary: Boolean) {
    companion object {
        private val BOUNDARY = Regex("""boundary\s*=\s*(?:"([^"]+)"|([^;\s]+))""", RegexOption.IGNORE_CASE)
        private const val BLANK = "\r\n\r\n"

        /** Con un NUL o un ESC, `grep` y los editores tratan el archivo entero como binario. */
        fun readable(text: String): Boolean = text.none { it.isISOControl() && it !in "\t\n\r\u000C" }

        fun of(text: String?, contentType: String?): ReadableBody = when {
            text == null || readable(text) -> ReadableBody(text, binary = false)
            else -> multipart(text, contentType) { part -> part.takeIf { readable(it) && '\uFFFD' !in it } }
                ?.let { ReadableBody(it, binary = false) } ?: ReadableBody(null, binary = true)
        }

        /**
         * Un formulario con una foto: quedan los campos de texto, y en el lugar de la foto, que es binaria. [decode] da el texto
         * de una parte, o null si no lo es. null si [contentType] no es un multipart.
         */
        fun multipart(body: String, contentType: String?, decode: (String) -> String?): String? {
            if (contentType?.trim()?.startsWith("multipart/", ignoreCase = true) != true) return null
            val boundary = BOUNDARY.find(contentType)?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } } ?: return null
            val parts = body.split("--$boundary")
            if (parts.size < 2) return null
            return parts.mapIndexed { index, part ->
                val start = part.indexOf(BLANK)
                if (index == 0 || start < 0) {
                    decode(part) ?: "\r\n(binario)\r\n"
                } else {
                    val head = part.substring(0, start + BLANK.length)
                    val content = part.substring(start + BLANK.length)
                    (decode(head) ?: "\r\n(binario)$BLANK") + (decode(content) ?: ("(binario)" + if (content.endsWith("\r\n")) "\r\n" else ""))
                }
            }.joinToString("--$boundary")
        }
    }
}
