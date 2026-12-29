package testigo.redact

import testigo.config.RedactPreset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Lo que se reconoce por su forma, sin una clave delante. */
class TextPatternsTest {
    private val all = Redactor(RedactRules.DEFAULT)

    /** Todos inventados. Van partidos para que ningún buscador de secretos los tome por reales. */
    private fun fake(vararg parts: String) = parts.joinToString("")

    private fun check(rule: String, vararg cases: Pair<String, String>) {
        cases.forEach { (text, expected) ->
            assertEquals(expected, all.text(text))
            if (text != expected) assertEquals(listOf(Finding(1, rule)), all.leaks(text), text)
            assertEquals(emptyList<Finding>(), all.leaks(expected), expected)
        }
    }

    @Test
    fun `las credenciales de servicios conocidos`() {
        listOf(
            fake("AI", "za", "SyA0falsa1falsa2falsa3falsa4falsa5fal"),
            fake("AK", "IA", "IOSFODNN7EXAMPLE"),
            fake("sk", "_test_", "falsa0123456789"),
            fake("gh", "p_", "falsa0123456789falsa0123456789falsa0"),
            fake("xo", "xb-", "0123456789-falsafalsa"),
            fake("ya", "29.", "falsa-0123456789-falsa"),
            fake("v4.", "local.", "falsa0123456789falsa0123456789"),
            fake("SG", ".", "falsa0123456789falsa", ".", "falsa0123456789falsa"),
            fake("APP", "_USR-", "0123456789012345-010101-falsafalsafalsa"),
            fake("falsa0123456789falsa01", ":APA", "91b", "falsa0123456789".repeat(8)),
        ).forEach { secret -> check("credencial", "D App: listo $secret fin" to "D App: listo *** fin") }
    }

    @Test
    fun `un usuario y su clave dentro de una URL, y una URL firmada`() {
        check(
            "credencial",
            "GET https://qa:Secr3ta!@api.test/v1" to "GET https://***@api.test/v1",
            "https://cuenta.blob.test/a.png?sv=2024&sig=falsa0123456789falsa012345%3D&se=1" to "https://cuenta.blob.test/a.png?sv=2024&sig=***&se=1",
            "http://localhost:8080/a@b https://api.test:443/x" to "http://localhost:8080/a@b https://api.test:443/x",
        )
        assertEquals(
            "https://b.s3.test/a?X-Amz-Credential=***&X-Amz-Date=20261229T000000Z&X-Amz-Security-Token=***&X-Amz-Signature=***",
            all.text("https://b.s3.test/a?X-Amz-Credential=falsa%2F20261229&X-Amz-Date=20261229T000000Z&X-Amz-Security-Token=falsa&X-Amz-Signature=0f9a"),
        )
        assertEquals("X-Firebase-AppCheck: ***", all.text("X-Firebase-AppCheck: falsa0"))
        assertEquals("Ocp-Apim-Subscription-Key: ***", all.text("Ocp-Apim-Subscription-Key: falsa0"))
    }

    @Test
    fun `un bearer corto, y la palabra bearer en una frase`() {
        check(
            "bearer",
            "D Http: enviando Bearer abc123 ahora" to "D Http: enviando Bearer *** ahora",
            "D Http: the bearer token is missing" to "D Http: the bearer token is missing",
            "D Http: bearer authentication failed" to "D Http: bearer authentication failed",
        )
    }

    @Test
    fun `un JWT cortado antes de la firma, sin firma o cifrado`() {
        val header = fake("ey", "JhbGciOiJIUzI1NiJ9")
        val payload = fake("ey", "JzdWIiOiJxYS11c2VyIn0")
        check(
            "jwt",
            "D App: $header.$payload" to "D App: ***",
            "D App: $header.${payload.take(8)}" to "D App: ***",
            "D App: $header.$payload. Listo" to "D App: *** Listo",
            // JWE: con `alg: dir` la segunda parte va vacía.
            "D App: $header..aXZmYWxzbw.Y2lmcmFkb2ZhbHNv.dGFnZmFsc28 fin" to "D App: *** fin",
            "D App: $header.Y2xhdmVmYWxzYQ.aXZmYWxzbw.Y2lmcmFkb2ZhbHNv.dGFnZmFsc28 fin" to "D App: *** fin",
        )
        assertEquals("D App: $header fin", all.text("D App: $header fin"))
    }

    @Test
    fun `los documentos de identidad con digito verificador`() {
        check(
            "documento de identidad",
            "cliente 12.345.678-5 activo" to "cliente *** activo",
            "cliente 12345678-5 activo" to "cliente *** activo",
            "cliente 10.000.013-K" to "cliente ***",
            "cpf 529.982.247-25" to "cpf ***",
            "cnpj 11.222.333/0001-81" to "cnpj ***",
            "cuit 20-12345678-6" to "cuit ***",
            "curp GODE561231HDFRRN04" to "curp ***",
            // El dígito no corresponde: es otra cosa.
            "build 12345678-4, 529.982.247-26 y 20-12345678-7" to "build 12345678-4, 529.982.247-26 y 20-12345678-7",
        )
        check(
            "iban",
            "abono a ES9121000418450200051332" to "abono a ***",
            "abono a ES91 2100 0418 4502 0005 1332 hoy" to "abono a *** hoy",
            "abono a ES9121000418450200051333" to "abono a ES9121000418450200051333",
        )
    }

    @Test
    fun `un archivo o una clase con arroba no es un email`() {
        check(
            "email",
            "correo de muñoz.quispe@empresa.com.pe" to "correo de ***",
            "D App: qa.uno%40empresa.com listo" to "D App: *** listo",
            "carga icono@2x.png y pkg@1.2.3.tgz" to "carga icono@2x.png y pkg@1.2.3.tgz",
            "clientId=android.media.AudioManager@fb0baaecom.empresa.util.MediaUtil" to "clientId=android.media.AudioManager@fb0baaecom.empresa.util.MediaUtil",
        )
    }

    @Test
    fun `un email pegado a otra palabra, con mayusculas o con la extension de un archivo`() {
        listOf(
            "ana@correo.miEmpresa.com" to "***",
            "ana@empresa.comEnviar" to "***",
            "ana@empresa.cOm ok" to "*** ok",
            "copia de ana@empresa.com.txt" to "copia de ***.txt",
            "escribe a ana@facebook.comHoy" to "escribe a ***",
        ).forEach { (text, expected) -> assertEquals(expected, all.text(text)) }
    }

    @Test
    fun `una tarjeta en una lista numerada, y bearer con cualquier mayuscula`() {
        assertEquals("1.***1111", all.text("1.4111 1111 1111 1111"))
        assertEquals("ratio 1.4111111111111111", all.text("ratio 1.4111111111111111"), "son los decimales de un número")
        assertEquals("BeArEr ***", all.text("BeArEr abcdef123456"))
    }

    @Test
    fun `cada patron es de un preset, y el leak scan dice cual falta`() {
        val base = setOf(RedactPreset.BASE)
        fun line(rule: String) = LeakAdvice.of(listOf(Leak(java.nio.file.Path.of("a.txt"), 1, rule)), base).line

        assertEquals("presets: [base, pii]", line("documento de identidad"))
        assertEquals("presets: [base, payments]", line("iban"))
    }
}
