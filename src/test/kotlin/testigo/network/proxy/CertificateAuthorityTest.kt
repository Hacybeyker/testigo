package testigo.network.proxy

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.cert.CertPathValidator
import java.security.cert.CertificateFactory
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.time.Duration
import java.time.Instant
import java.util.Date
import kotlin.io.path.readText
import kotlin.io.path.writeText

class CertificateAuthorityTest {

    @TempDir
    lateinit var tmp: Path

    @Test
    fun `una clave que no es la del certificado no sirve, y se crea otra autoridad`() {
        val (one, two) = listOf("uno", "dos").map { name -> tmp.resolve(name).also { CertificateAuthority.load(it) } }
        java.nio.file.Files.copy(two.resolve("testigo-ca.key"), one.resolve("testigo-ca.key"), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        assertEquals(null, CertificateAuthority.existing(one))

        val fresh = CertificateAuthority.load(one)
        fresh.leaf("api.test").verify(fresh.certificate.publicKey)
        assertEquals(fresh.certificate, CertificateAuthority.existing(one)!!.certificate)
    }

    @Test
    fun `se crea una vez por maquina, y la clave solo la lee su dueño`() {
        val first = CertificateAuthority.load(tmp.resolve("proxy"))
        val again = CertificateAuthority.load(tmp.resolve("proxy"))

        assertEquals(first.certificate, again.certificate)
        assertNotEquals(first.certificate.subjectX500Principal, CertificateAuthority.load(tmp.resolve("otra")).certificate.subjectX500Principal)
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(tmp.resolve("proxy/testigo-ca.key"))))
        assertTrue(first.pem.startsWith("-----BEGIN CERTIFICATE-----\n"))
        assertTrue(Regex("[0-9a-f]{8}").matches(first.androidName))
    }

    @Test
    fun `una por vencer o dañada se reemplaza`() {
        val dir = tmp.resolve("proxy")
        val first = CertificateAuthority.load(dir)
        assertNotEquals(first.certificate, CertificateAuthority.load(dir, now = Instant.now().plus(Duration.ofDays(3640))).certificate)

        val key = dir.resolve("testigo-ca.key")
        key.writeText(key.readText().take(60))
        assertNull(CertificateAuthority.existing(dir))
        assertEquals(CertificateAuthority.load(dir).certificate, CertificateAuthority.existing(dir)!!.certificate)
    }

    @Test
    fun `el certificado de un dominio pasa la validacion de Java con esa autoridad, y no puede firmar otros`() {
        val ca = CertificateAuthority.load(tmp)
        val now = Instant.now()

        listOf("api.example.com" to (2 to "api.example.com"), "10.0.2.2" to (7 to "10.0.2.2")).forEach { (host, name) ->
            val leaf = ca.leaf(host)
            val path = CertificateFactory.getInstance("X.509").generateCertPath(listOf(leaf))
            val parameters = PKIXParameters(setOf(TrustAnchor(ca.certificate, null))).apply { isRevocationEnabled = false; date = Date.from(now) }
            CertPathValidator.getInstance("PKIX").validate(path, parameters)
            assertEquals(listOf(listOf(name.first, name.second)), leaf.subjectAlternativeNames.map { it.toList() })
            assertEquals(listOf("1.3.6.1.5.5.7.3.1"), leaf.extendedKeyUsage)
            assertEquals(-1, leaf.basicConstraints)
            assertTrue(Duration.between(leaf.notBefore.toInstant(), leaf.notAfter.toInstant()) < Duration.ofDays(398))
        }
        assertEquals(0, ca.certificate.basicConstraints)
    }

    @Test
    fun `DER con numeros grandes y largos de mas de un byte`() {
        assertEquals("06092a864886f70d01010b", hex(Der.oid("1.2.840.113549.1.1.11")))
        assertEquals("02020080", hex(Der.integer(BigInteger.valueOf(128))))
        assertEquals("0481c8", hex(Der.octets(ByteArray(200))).take(6))
        assertEquals("30820100", hex(Der.sequence(ByteArray(256))).take(8))
        assertEquals("170d3439313233313233353935395a", hex(Der.time(Instant.parse("2049-12-31T23:59:59Z"))))
        assertEquals("180f32303530303130313030303030305a", hex(Der.time(Instant.parse("2050-01-01T00:00:00Z"))))
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
}
