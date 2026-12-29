package testigo.redact

import testigo.config.RedactConfig
import testigo.config.RedactPreset
import java.text.Normalizer

/** Patrones que se buscan en todo el texto, no solo como valor de una clave. */
enum class TextPattern(val label: String) {
    PRIVATE_KEY("clave privada"),
    BEARER("bearer"),
    JWT("jwt"),

    /** Lo que se reconoce por el comienzo que le pone cada servicio (`AIza…`, `ghp_…`), y la clave de `https://usuario:clave@…`. */
    CREDENTIAL("credencial"),
    EMAIL("email"),

    /** RUT, CPF, CNPJ, CUIT y CURP: con su dígito verificador correcto. */
    NATIONAL_ID("documento de identidad"),
    IBAN("iban"),

    /** De 13 a 19 dígitos que empiezan como una tarjeta (2 a 6) y pasan Luhn. Quedan los últimos 4. */
    CARD("card_luhn"),
}

/**
 * Qué se enmascara. Claves y headers van normalizados con [normalize]: `access_token`, `accessToken` y
 * `Access-Token` son la misma clave, y `contraseña` es la misma que `contrasena`.
 */
data class RedactRules(
    val headers: Set<String> = emptySet(),
    /** Claves que se enmascaran en JSON (a cualquier profundidad) y en texto. Incluye los headers. */
    val keys: Set<String> = emptySet(),
    /** Las de [keys] que siguen siendo la misma clave con algo delante: `userPassword`, `X-Access-Token`. Solo de los presets. */
    val endings: Set<String> = emptySet(),
    /** Claves de tarjeta: de su valor quedan los últimos 4 dígitos. */
    val lastFour: Set<String> = emptySet(),
    val patterns: Set<TextPattern> = emptySet(),
    /** De dónde salen: los de `redact.presets`. */
    val presets: Set<RedactPreset> = emptySet(),
) {
    /** La clave declarada que nombra [name], normalizada. null si ninguna. */
    fun keyOf(name: String): String? {
        val plain = plain(name)
        val whole = fold(plain)
        if (whole in keys) return whole
        // `password2`, `correo1`.
        val end = plain.indexOfLast { !it.isDigit() } + 1
        for (start in end - 1 downTo maxOf(0, end - MAX_KEY_LENGTH)) {
            if (startsWord(plain, start)) fold(plain.substring(start, end)).takeIf { it in endings }?.let { return it }
        }
        return GLUED.firstOrNull { it in endings && whole.endsWith(it) }
    }

    /** La clave que nombra el id o la ayuda de un campo de la pantalla: `etDocumentNumber`, `password_input`, `Ingresa tu DNI`. */
    fun keyOfField(label: String): String? {
        val words = WORD.findAll(label.substringAfterLast('/')).map { it.value }.toList()
        if (words.any { it.lowercase() in NOT_FIELDS }) return null
        return (minOf(words.size, MAX_KEY_WORDS) downTo 1).firstNotNullOfOrNull { size ->
            words.windowed(size).firstNotNullOfOrNull { keyOf(it.joinToString("")) }
        }
    }

    companion object {
        /** Las palabras de un nombre: `documentNumber`, `document_number`, `N° de documento`. */
        private val WORD = Regex("""\p{Lu}+(?!\p{Ll})|\p{Lu}?\p{Ll}+|\d+""")
        private const val MAX_KEY_WORDS = 3
        private const val MAX_KEY_LENGTH = 24

        /** Las que ninguna palabra lleva al final por casualidad: también valen pegadas en minúsculas, `userpassword`. */
        private val GLUED = listOf("password", "passwd", "contrasena", "token", "secret", "apikey")

        /** Nombran una clave sin llevar su valor: `forgot_password_button`, `emailLabel`. */
        private val NOT_FIELDS = setOf("button", "btn", "label", "lbl", "title", "link", "icon", "ic", "image", "img", "error", "toggle", "forgot")
        private val ESCAPED = Regex("""\\+u([0-9A-Fa-f]{4})""")
        private val ACCENTS = Regex("""\p{M}+""")

        /** Sin reglas: solo se enmascaran las variables de los flows. */
        val NONE = RedactRules()

        /** El leak scan siempre busca estos, aunque el preset `base` esté desactivado: nunca son evidencia válida. */
        val ALWAYS_SCANNED: Set<TextPattern> = setOf(TextPattern.PRIVATE_KEY, TextPattern.BEARER, TextPattern.JWT)

        fun of(config: RedactConfig): RedactRules {
            val presets = config.presets.distinct().map(RedactPresets::of)
            val headers = (presets.flatMap { it.headers } + config.headers).normalized()
            return RedactRules(
                headers = headers,
                keys = (presets.flatMap { it.keys } + config.jsonKeys).normalized() + headers,
                endings = presets.flatMap { it.keys + it.headers.filter { header -> header == "Authorization" } - it.exact.toSet() }.normalized(),
                lastFour = presets.flatMap { it.lastFour }.normalized(),
                patterns = presets.flatMap { it.patterns }.toSet(),
                presets = config.presets.toSet(),
            )
        }

        /** Seguro por defecto: todos los presets activos. */
        val DEFAULT: RedactRules = of(RedactConfig())

        fun normalize(key: String): String = fold(plain(key))

        /** Sin tildes ni escapes, con sus mayúsculas y separadores. */
        private fun plain(key: String): String {
            val written = if ('\\' in key) ESCAPED.replace(key) { it.groupValues[1].toInt(16).toChar().toString() } else key
            return if (written.all { it.code < 0x80 }) written else ACCENTS.replace(Normalizer.normalize(written, Normalizer.Form.NFD), "")
        }

        private fun fold(plain: String): String = plain.lowercase().filter { it.isLetterOrDigit() }

        /** En [index] empieza otra palabra del nombre: `user_password`, `userPassword`, `userOTPToken`. */
        private fun startsWord(name: String, index: Int): Boolean {
            val c = name[index]
            val before = name.getOrNull(index - 1) ?: return true
            return c.isLetter() && (!before.isLetter() || c.isUpperCase() && (before.isLowerCase() || name.getOrNull(index + 1)?.isLowerCase() == true))
        }

        private fun List<String>.normalized(): Set<String> = map(::normalize).filter { it.isNotEmpty() }.toSet()
    }
}

/** Reglas genéricas incluidas en el runner. Cada proyecto activa las que le apliquen en `redact.presets`. */
object RedactPresets {

    class Preset(
        val headers: List<String>,
        val keys: List<String>,
        val lastFour: List<String> = emptyList(),
        val patterns: List<TextPattern>,
        /** Solo tal cual: `tipoDocumento` o `tipoTarjeta` no llevan el número. */
        val exact: List<String> = emptyList(),
    )

    fun of(preset: RedactPreset): Preset = when (preset) {
        RedactPreset.BASE -> BASE
        RedactPreset.PII -> PII
        RedactPreset.PAYMENTS -> PAYMENTS
    }

    private val BASE = Preset(
        headers = listOf("Authorization", "Proxy-Authorization", "Cookie", "Set-Cookie", "X-Api-Key", "X-Auth-Token"),
        keys = listOf(
            "password", "passwd", "newPassword", "oldPassword", "currentPassword", "confirmPassword", "passwordConfirmation",
            "pin", "otp", "token", "accessToken", "refreshToken", "idToken", "authToken", "sessionToken", "secret", "clientSecret", "apiKey", "pwd", "passphrase", "passcode", "pinCode", "otpCode", "verificationCode", "smsCode", "mfaCode",
            "jwt", "sessionId", "jsessionid", "phpsessid", "privateKey", "secretKey", "secretAccessKey",
            "contraseña", "clave", "claveSecreta", "claveActual", "claveAnterior", "claveDigital", "codigoVerificacion", "senha",
            "cookies", "signature", "credential", "subscriptionKey", "appCheck",
        ),
        patterns = listOf(TextPattern.PRIVATE_KEY, TextPattern.BEARER, TextPattern.JWT, TextPattern.CREDENTIAL),
        exact = listOf("cookies"),
    )

    private val PII = Preset(
        headers = emptyList(),
        keys = listOf(
            "email", "phone", "phoneNumber", "mobilePhone", "cellphone", "document", "documentNumber", "dni", "ssn",
            "birthDate", "dateOfBirth", "dob", "mobileNumber", "emailAddress", "passport", "passportNumber", "firstName", "lastName", "fullName",
            "correo", "correoElectronico", "telefono", "telefone", "celular", "documento", "numeroDocumento", "nroDocumento", "numDocumento",
            "documentoIdentidad", "cedula", "pasaporte", "fechaNacimiento", "fecNacimiento", "direccion", "domicilio",
            "nombres", "apellidos", "apellidoPaterno", "apellidoMaterno", "primerNombre", "nombreCompleto",
            "ruc", "rut", "cuit", "cuil", "cpf", "cnpj", "curp", "rfc", "nie", "nif", "nss",
        ),
        patterns = listOf(TextPattern.EMAIL, TextPattern.NATIONAL_ID),
        exact = listOf("document", "documento", "direccion", "domicilio"),
    )

    private val PAYMENTS = Preset(
        headers = emptyList(),
        keys = listOf(
            "cardNumber", "pan", "cvv", "cvc", "securityCode", "expirationDate", "expiryDate", "cvv2", "cvc2", "cvn", "accountNumber", "iban",
            "tarjeta", "numeroTarjeta", "nroTarjeta", "codigoSeguridad", "numeroCuenta", "nroCuenta", "cci", "cbu", "clabe",
        ),
        lastFour = listOf("cardNumber", "pan", "tarjeta", "numeroTarjeta", "nroTarjeta"),
        patterns = listOf(TextPattern.CARD, TextPattern.IBAN),
        exact = listOf("pan", "tarjeta"),
    )
}
