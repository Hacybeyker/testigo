package testigo.redact

import testigo.config.RedactConfig
import testigo.config.RedactPreset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Qué claves traen los presets. */
class PresetKeysTest {
    private val all = Redactor(RedactRules.DEFAULT)

    private fun visible(redactor: Redactor, keys: String): List<String> =
        keys.split(Regex("\\s+")).filter { it.isNotEmpty() && "valor1" in redactor.text("""{"$it":"valor1"}""") + redactor.text("D App: $it=valor1") }

    @Test
    fun `las claves en espanol y en portugues`() {
        assertEquals(
            emptyList<String>(),
            visible(
                all,
                """
                clave contraseña contrasena senha pwd claveSecreta codigoVerificacion jwt sessionId JSESSIONID PHPSESSID csrfToken
                correo correoElectronico telefono telefone celular documento numeroDocumento nroDocumento cedula ruc rut cuit cuil cpf cnpj curp rfc nie nif nss
                pasaporte passport fechaNacimiento direccion domicilio nombres apellidos apellidoPaterno firstName lastName fullName emailAddress
                iban cci cbu clabe numeroCuenta accountNumber tarjeta numeroTarjeta cvv2 cvc2 codigoSeguridad
                """,
            ),
        )
    }

    @Test
    fun `una clave con algo delante es la misma clave`() {
        assertEquals(
            emptyList<String>(),
            visible(all, "userPassword user_password loginPin X-Access-Token X-CSRF-Token pushToken userEmail homePhone customerCardNumber X-Goog-Api-Key nuevaClave correo2 cliente_dni userpassword"),
        )
        assertEquals("""{"customerCardNumber":"***1112"}""", all.text("""{"customerCardNumber":"4111111111111112"}"""))
        assertEquals("X-Authorization: ***", all.text("X-Authorization: Basic cWE6eA=="))
    }

    @Test
    fun `una palabra que solo termina igual, o que no lleva un dato, no cambia`() {
        val keys = "spin loginPinned tokens maxTokens company tipoDocumento urlDocument codigo code key exp status errorCode fechaVencimiento address name nombre panel"
        assertEquals(keys.split(" "), visible(all, keys))
        // Una clave propia se busca tal cual: con `id`, `screenId` no es la misma.
        assertEquals(listOf("screenId"), visible(Redactor(RedactRules.of(RedactConfig(presets = listOf(RedactPreset.BASE), jsonKeys = listOf("id")))), "id screenId"))
    }

    @Test
    fun `lo que Android llama token o sesion y no es un secreto queda a la vista`() {
        listOf(
            "D ActivityManager: token=Token{2fd6a14 ActivityRecord{b46dc67 u0 com.app/.Main t61}}",
            "D ActivityManager: Destroying ActivityRecord{fd45985 token=android.os.BinderProxy@af8ea9b {com.app/com.app.Main}}",
            "D WindowManager: windowToken=android.os.BinderProxy@af8ea9b mCurToken: android.os.Binder@cb2bac0",
            "D WindowManager: opening app wtoken = AppWindowToken{5eb4ce6 token=Token{81a1f41 ActivityRecord{d6fa628 u0 com.app/.Main t385}}}, allDrawn= false",
            "D AudioTrack: sessionId: 3377",
            "I Contacts: onQueryComplete token:59 listener:CallLog",
            "D InCall: query complete for token: -1",
            "I Upload: passport token == null",
            "I TrafficMonitor: tx_speed:858688.8111888113,rto:0.5267857142857143",
        ).forEach { line ->
            assertEquals(line, all.text(line))
            assertEquals(emptyList<Finding>(), all.leaks(line))
        }
        // Un token de banco son 6 dígitos, y el código de un SMS puede ser de 4.
        assertEquals("D Pago: token: ***", all.text("D Pago: token: 482913"))
        assertEquals("D Pago: token=***", all.text("D Pago: token=4821"))
        assertEquals("""{"sessionId":"***"}""", all.text("""{"sessionId":"9f2c-77"}"""))
    }
}
