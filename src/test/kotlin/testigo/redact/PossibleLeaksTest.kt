package testigo.redact

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.Base64
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/** Lo que parece un dato y no se puede enmascarar con seguridad: se avisa para que una persona lo mire. */
class PossibleLeaksTest {
    private val redactor = Redactor(RedactRules.DEFAULT, mapOf("USUARIO" to "qauser01"))

    private fun base64(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())

    private fun possible(text: String) = redactor.possibleLeaks(text).map { it.rule }

    @Test
    fun `una clave seguida de un valor sin un separador conocido`() {
        listOf(
            "D Login: password Secreta1", "D Login: password -> Secreta1", "D Login: password(Secreta1)", "D Login: contraseña es Secreta1",
            "D Login: \"password\", \"Secreta1\"", "D Login: password | Secreta1", "D Login: user_password Secreta1",
        ).forEach { assertEquals(1, possible(it).size, it) }
        assertEquals(listOf("posible clave pin"), possible("D Login: PIN 4321"))
        assertEquals(listOf("posible clave otp"), possible("D Login: tu otp es 482913"))
    }

    @Test
    fun `un base64 que decodificado tiene un dato`() {
        assertEquals(listOf("base64 con clave password"), possible("D Net: body=${base64("""{"password":"Secreta1"}""")}"))
        assertEquals(listOf("base64 con variable USUARIO"), possible("D Net: x ${base64("qauser01:Secreta1")} y"))
        assertEquals(listOf("base64 con usuario y clave"), possible("D Net: Basic ${base64("otro:Secreta1")}"))
        assertEquals(listOf("base64 con email"), possible("D Net: ${base64("""{"x":"juana@test.com"}""").trimEnd('=')}"))
    }

    @Test
    fun `una tarjeta con otros separadores`() {
        assertEquals(listOf("posible tarjeta"), possible("D Pago: 4111_1111_1111_1111"))
        assertEquals(listOf("posible tarjeta"), possible("D Pago: 4111\u20131111\u20131111\u20131111"))
        assertEquals(emptyList<String>(), possible("D Pago: 4111_1111_1111_1112"))
    }

    @Test
    fun `lo que no es un dato, ya esta enmascarado o ya lo encontro el leak scan no se repite`() {
        listOf(
            "D Login: password ***", "D Login: password -> ****", "D Login: password field is empty", "D Login: password_v2.js cargado", "D Login: pin 4",
            "D Login: password length 8", "D Login: password=***, intento 1234", "D Login: password: *** 12345", "D Ui: pinned 1234", "D Ui: token 12345678",
            "I Choreographer: AbstractActivityController2 com/empresa/app/pantallas/LoginActivity", "D Img: ${base64("hola, esto es un texto largo")}",
            "D Login: password=Secreta1", "D Login: password=x9 y password Secreta1",
        ).forEach { assertEquals(emptyList<String>(), possible(it), it) }
    }

    @Test
    fun `el leak scan los separa de los que dejan la evidencia no apta`(@TempDir dir: Path) {
        dir.resolve("logcat.txt").writeText("D Login: listo\nD Login: password Secreta1\n")
        dir.resolve("raw").createDirectories().resolve("logcat.txt").writeText("D Login: password Secreta1\n")

        val scan = LeakScanner.scan(dir, redactor)

        assertEquals(emptyList<Leak>(), scan.leaks)
        assertEquals(listOf(Leak(Path.of("logcat.txt"), 2, "posible clave password")), scan.possible)
    }
}
