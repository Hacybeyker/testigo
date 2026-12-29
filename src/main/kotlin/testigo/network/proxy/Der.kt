package testigo.network.proxy

import java.math.BigInteger
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Lo justo de DER (ASN.1) para escribir un certificado X.509: el JDK los lee y los firma, pero no tiene cómo armarlos. */
internal object Der {
    private val GENERALIZED = DateTimeFormatter.ofPattern("yyyyMMddHHmmss'Z'").withZone(ZoneOffset.UTC)
    private val UTC = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(ZoneOffset.UTC)

    fun sequence(vararg parts: ByteArray): ByteArray = tagged(0x30, join(*parts))
    fun set(vararg parts: ByteArray): ByteArray = tagged(0x31, join(*parts))
    fun integer(value: BigInteger): ByteArray = tagged(0x02, value.toByteArray())
    fun boolean(value: Boolean): ByteArray = tagged(0x01, byteArrayOf(if (value) -1 else 0))
    fun utf8(text: String): ByteArray = tagged(0x0C, text.toByteArray())
    fun octets(content: ByteArray): ByteArray = tagged(0x04, content)

    /** [unused]: cuántos de los últimos bits no cuentan. */
    fun bits(content: ByteArray, unused: Int = 0): ByteArray = tagged(0x03, byteArrayOf(unused.toByte()) + content)

    /** `[n]` que envuelve un valor completo. */
    fun explicit(number: Int, content: ByteArray): ByteArray = tagged(0xA0 or number, content)

    /** `[n]` que reemplaza la etiqueta de un valor simple. */
    fun implicit(number: Int, content: ByteArray): ByteArray = tagged(0x80 or number, content)

    /** RFC 5280: hasta 2049, con el año en dos cifras. */
    fun time(instant: Instant): ByteArray =
        if (instant.atZone(ZoneOffset.UTC).year < 2050) tagged(0x17, UTC.format(instant).toByteArray()) else tagged(0x18, GENERALIZED.format(instant).toByteArray())

    fun oid(dotted: String): ByteArray {
        val numbers = dotted.split('.').map { it.toInt() }
        val content = mutableListOf((numbers[0] * 40 + numbers[1]).toByte())
        numbers.drop(2).forEach { number ->
            val groups = generateSequence(number) { it ushr 7 }.takeWhile { it > 0 }.toList().ifEmpty { listOf(0) }.asReversed()
            groups.forEachIndexed { index, group -> content.add(((group and 0x7F) or (if (index < groups.lastIndex) 0x80 else 0)).toByte()) }
        }
        return tagged(0x06, content.toByteArray())
    }

    fun join(vararg parts: ByteArray): ByteArray = parts.fold(ByteArray(0)) { all, part -> all + part }

    private fun tagged(tag: Int, content: ByteArray): ByteArray = byteArrayOf(tag.toByte()) + length(content.size) + content

    private fun length(size: Int): ByteArray {
        if (size < 0x80) return byteArrayOf(size.toByte())
        val bytes = BigInteger.valueOf(size.toLong()).toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
        return byteArrayOf((0x80 or bytes.size).toByte()) + bytes
    }
}
