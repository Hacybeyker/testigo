package testigo.network.proxy

import testigo.TestigoException
import testigo.util.reason
import java.io.IOException
import java.math.BigInteger
import java.net.InetAddress
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.io.path.exists
import kotlin.io.path.readBytes

/**
 * La autoridad con la que testigo firma, en esta máquina, el certificado de cada dominio que lee. Se crea la primera vez y
 * queda en [dir]: la clave no sale de ahí ni se comparte, así que cada máquina tiene la suya. Solo la acepta quien la
 * instaló: un emulador con adbd como root durante la corrida, o un teléfono donde alguien la instaló a mano.
 */
class CertificateAuthority private constructor(val certificate: X509Certificate, private val key: PrivateKey) {
    /** Una para todos los dominios: crear una por dominio no protege nada más, porque vive lo que dura la corrida. */
    private val leafKeys: KeyPair by lazy(::keyPair)
    private val contexts = ConcurrentHashMap<String, SSLContext>()

    val pem: String get() = pem("CERTIFICATE", certificate.encoded)

    /** El nombre con el que Android busca una autoridad en sus carpetas: el `subject_hash_old` de OpenSSL. */
    val androidName: String
        get() {
            val md5 = MessageDigest.getInstance("MD5").digest(certificate.subjectX500Principal.encoded)
            return "%02x%02x%02x%02x".format(md5[3], md5[2], md5[1], md5[0])
        }

    /** Para atender como [host] a quien confía en esta autoridad. */
    fun contextFor(host: String): SSLContext = contexts.computeIfAbsent(host.lowercase()) { name ->
        val store = KeyStore.getInstance("PKCS12").apply { load(null, null) }
        store.setKeyEntry("testigo", leafKeys.private, CharArray(0), arrayOf(leaf(name), certificate))
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, CharArray(0)) }
        SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
    }

    internal fun leaf(host: String, now: Instant = Instant.now()): X509Certificate {
        val address = if (IP.matches(host)) InetAddress.getByName(host).address else null
        val name = if (address != null) Der.implicit(7, address) else Der.implicit(2, host.toByteArray())
        return sign(
            subject = name("testigo"),
            issuer = certificate.subjectX500Principal.encoded,
            publicKey = leafKeys.public,
            signer = key,
            from = now.minus(CLOCK_MARGIN),
            to = minOf(now.plus(LEAF_LIFE), certificate.notAfter.toInstant()),
            extensions = listOf(
                extension("2.5.29.15", critical = true, Der.bits(byteArrayOf(0x80.toByte()), unused = 7)),
                extension("2.5.29.37", critical = false, Der.sequence(Der.oid("1.3.6.1.5.5.7.3.1"))),
                extension("2.5.29.17", critical = true, Der.sequence(name)),
            ),
        )
    }

    companion object {
        const val CERTIFICATE_FILE = "testigo-ca.crt"
        private const val KEY_FILE = "testigo-ca.key"
        private const val LOCK_FILE = "testigo-ca.lock"
        private const val SIGNATURE = "SHA256withECDSA"
        private const val SIGNATURE_OID = "1.2.840.10045.4.3.2"
        private val IP = Regex("""\d{1,3}(?:\.\d{1,3}){3}|[0-9a-fA-F:]*:[0-9a-fA-F:.]*""")
        private val CA_LIFE = Duration.ofDays(3650)

        /** Android y los navegadores no aceptan más de 398 días. */
        private val LEAF_LIFE = Duration.ofDays(365)

        /** El reloj de un emulador puede ir atrasado. */
        private val CLOCK_MARGIN = Duration.ofDays(2)

        /** La de esta máquina; si no hay, o le queda menos de un mes, crea una. */
        fun load(dir: Path, now: Instant = Instant.now()): CertificateAuthority {
            fun current() = read(dir)?.takeIf { it.certificate.notAfter.toInstant() > now.plus(Duration.ofDays(30)) }
            return try {
                current() ?: run {
                    Files.createDirectories(dir)
                    // Dos primeras corridas a la vez crearían dos, y quedaría la clave de una con el certificado de la otra.
                    FileChannel.open(dir.resolve(LOCK_FILE), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                        channel.lock().use { current() ?: create(now).also { write(dir, it) } }
                    }
                }
            } catch (e: IOException) {
                throw TestigoException("No pude preparar el certificado del proxy en $dir: ${e.reason()}")
            }
        }

        /** La que ya existe, sin crear nada. */
        fun existing(dir: Path): CertificateAuthority? = try {
            read(dir)
        } catch (_: IOException) {
            null
        }

        private fun read(dir: Path): CertificateAuthority? {
            val certificate = dir.resolve(CERTIFICATE_FILE)
            val key = dir.resolve(KEY_FILE)
            if (!certificate.exists() || !key.exists()) return null
            return try {
                val x509 = CertificateFactory.getInstance("X.509").generateCertificate(certificate.readBytes().inputStream()) as X509Certificate
                val encoded = Base64.getMimeDecoder().decode(String(key.readBytes()).lines().filterNot { it.startsWith("-----") }.joinToString(""))
                val private = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(encoded))
                CertificateAuthority(x509, private).takeIf { pair(private, x509.publicKey) }
            } catch (_: GeneralSecurityException) {
                null // cortados, editados o de dos autoridades distintas: se crea otra
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        /** Con una clave que no es la del certificado, la app rechazaría todo y nada diría por qué. */
        private fun pair(private: PrivateKey, public: PublicKey): Boolean {
            val text = "testigo".toByteArray()
            val signed = Signature.getInstance(SIGNATURE).run { initSign(private); update(text); sign() }
            return Signature.getInstance(SIGNATURE).run { initVerify(public); update(text); verify(signed) }
        }

        private fun create(now: Instant): CertificateAuthority {
            val keys = keyPair()
            // Un nombre por máquina: con el mismo, dos autoridades instaladas en un teléfono no se distinguirían.
            val id = ByteArray(3).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
            val subject = name("testigo $id")
            val certificate = sign(
                subject = subject,
                issuer = subject,
                publicKey = keys.public,
                signer = keys.private,
                from = now.minus(CLOCK_MARGIN),
                to = now.plus(CA_LIFE),
                extensions = listOf(
                    // Solo firma certificados de servidores, no otras autoridades.
                    extension("2.5.29.19", critical = true, Der.sequence(Der.boolean(true), Der.integer(BigInteger.ZERO))),
                    extension("2.5.29.15", critical = true, Der.bits(byteArrayOf(0x04), unused = 2)),
                ),
            )
            return CertificateAuthority(certificate, keys.private)
        }

        private fun write(dir: Path, ca: CertificateAuthority) {
            replace(dir.resolve(KEY_FILE), pem("PRIVATE KEY", ca.key.encoded), private = true)
            replace(dir.resolve(CERTIFICATE_FILE), ca.pem, private = false)
        }

        /** Los permisos van desde que el archivo existe: la clave no se puede leer ni un momento. */
        private fun replace(file: Path, text: String, private: Boolean) {
            val temporary = file.resolveSibling("${file.fileName}.nuevo")
            Files.deleteIfExists(temporary)
            if (private && Files.getFileStore(file.parent).supportsFileAttributeView("posix")) {
                Files.createFile(temporary, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            }
            Files.writeString(temporary, text, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }

        private fun keyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

        private fun name(commonName: String): ByteArray = Der.sequence(Der.set(Der.sequence(Der.oid("2.5.4.3"), Der.utf8(commonName))))

        private fun extension(oid: String, critical: Boolean, value: ByteArray): ByteArray =
            if (critical) Der.sequence(Der.oid(oid), Der.boolean(true), Der.octets(value)) else Der.sequence(Der.oid(oid), Der.octets(value))

        private fun sign(
            subject: ByteArray,
            issuer: ByteArray,
            publicKey: PublicKey,
            signer: PrivateKey,
            from: Instant,
            to: Instant,
            extensions: List<ByteArray>,
        ): X509Certificate {
            val algorithm = Der.sequence(Der.oid(SIGNATURE_OID))
            val body = Der.sequence(
                Der.explicit(0, Der.integer(BigInteger.TWO)),
                Der.integer(BigInteger(127, SecureRandom()).add(BigInteger.ONE)),
                algorithm,
                issuer,
                Der.sequence(Der.time(from), Der.time(to)),
                subject,
                publicKey.encoded,
                Der.explicit(3, Der.sequence(*extensions.toTypedArray())),
            )
            val signature = Signature.getInstance(SIGNATURE).run {
                initSign(signer)
                update(body)
                sign()
            }
            return CertificateFactory.getInstance("X.509")
                .generateCertificate(Der.sequence(body, algorithm, Der.bits(signature)).inputStream()) as X509Certificate
        }

        private fun pem(label: String, content: ByteArray): String =
            "-----BEGIN $label-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(content) + "\n-----END $label-----\n"
    }
}
