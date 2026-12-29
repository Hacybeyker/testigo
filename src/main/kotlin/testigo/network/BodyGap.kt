package testigo.network

/** Lo que se dice cuando un body no está entero en la evidencia. Sin esto, uno cortado pasa por completo y uno perdido, por vacío. */
internal object BodyGap {
    /** [bytes] null: no se sabe cuántos eran. */
    fun lost(bytes: Long?): String = "Chucker no lo guardó" + bytes?.let { ": ${bytes(it)}" }.orEmpty()

    /** [total] null: iba comprimido y no se sabe cuánto medía. */
    fun cut(by: String, stored: Long, total: Long?): String =
        if (total == null) "$by guardó solo los primeros ${bytes(stored)}" else "$by guardó $stored de ${bytes(total)}"

    fun unread(read: Long, total: Long): String = "la app leyó $read de ${bytes(total)}"

    fun notText(bytes: Long?): String = "no se guardó como texto" + bytes?.takeIf { it > 0 }?.let { ": ${bytes(it)}" }.orEmpty()

    /** [format]: el `Content-Encoding`. Solo se repite uno conocido: lo escribe el servidor. */
    fun compressed(format: String?): String = "comprimido con ${format?.takeIf { it in setOf("br", "zstd", "compress") } ?: "otro formato"}"

    private fun bytes(count: Long): String = if (count == 1L) "1 byte" else "$count bytes"
}
