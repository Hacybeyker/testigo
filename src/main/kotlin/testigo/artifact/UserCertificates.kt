package testigo.artifact

import java.nio.file.Path
import java.util.zip.ZipFile

/**
 * Si un APK o AAB acepta los certificados que instala el usuario, como hace una app con `<certificates src="user" />` en su
 * `network_security_config`. Desde Android 7 ninguna los acepta si no lo dice. Solo lee el archivo local.
 */
object UserCertificates {
    /** null si el archivo no se pudo leer como zip. Android no mira `debug-overrides` en un build que no es [debuggable]. */
    fun accepted(artifact: Path, debuggable: Boolean): Boolean? = runCatching {
        ZipFile(artifact.toFile()).use { zip ->
            zip.entries().asSequence()
                // Con recursos acortados el nombre no dice nada (`res/8t.xml`), así que se reconoce por el contenido.
                .filter { it.name.endsWith(".xml") && ("res/" in it.name) && it.size in 1..MAX_SIZE }
                .any { entry -> zip.getInputStream(entry).use { trusts(it.readBytes(), debuggable) } }
        }
    }.getOrNull()

    /** El XML está compilado, pero sus textos no: en UTF-8 (AAB y casi todo APK) o en UTF-16. */
    internal fun trusts(xml: ByteArray, debuggable: Boolean = true): Boolean = listOf(Charsets.UTF_8, Charsets.UTF_16LE).any { charset ->
        fun has(text: String) = ChuckerDetector.contains(xml, text.toByteArray(charset))
        has("network-security-config") && has("certificates") && hasUser(xml, charset) && (debuggable || !has("debug-overrides"))
    }

    /** `user` como texto entero: con su largo delante, no dentro de otra palabra. */
    private fun hasUser(xml: ByteArray, charset: java.nio.charset.Charset): Boolean =
        ChuckerDetector.contains(xml, (if (charset == Charsets.UTF_8) byteArrayOf(4) else byteArrayOf(4, 0)) + "user".toByteArray(charset))

    private const val MAX_SIZE = 64L * 1024
}
