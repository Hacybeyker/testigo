package testigo.redact

import testigo.config.RedactConfig
import testigo.config.RedactPreset
import java.text.Normalizer

/** Patrones que se buscan en todo el texto, no solo como valor de una clave. */
enum class TextPattern(val label: String) {
    PRIVATE_KEY("clave privada"),
    BEARER("bearer"),
    JWT("jwt"),
    EMAIL("email"),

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
    /** Claves de tarjeta: de su valor quedan los últimos 4 dígitos. */
    val lastFour: Set<String> = emptySet(),
    val patterns: Set<TextPattern> = emptySet(),
    /** De dónde salen: los de `redact.presets`. */
    val presets: Set<RedactPreset> = emptySet(),
) {
    /** La clave declarada que nombra [name], normalizada. null si ninguna. */
    fun keyOf(name: String): String? = normalize(name).takeIf { it in keys }

    /** La clave que nombra el id o la ayuda de un campo de la pantalla: `etDocumentNumber`, `password_input`, `Ingresa tu DNI`. */
    fun keyOfField(label: String): String? {
        val words = WORD.findAll(label.substringAfterLast('/')).map { it.value }.toList()
        if (words.any { it.lowercase() in NOT_FIELDS }) return null
        return (minOf(words.size, MAX_KEY_WORDS) downTo 1).firstNotNullOfOrNull { size ->
            words.windowed(size).firstNotNullOfOrNull { keyOf(it.joinToString("")) }
        }
    }

    companion object {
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
                lastFour = presets.flatMap { it.lastFour }.normalized(),
                patterns = presets.flatMap { it.patterns }.toSet(),
                presets = config.presets.toSet(),
            )
        }

        /** Seguro por defecto: todos los presets activos. */
        val DEFAULT: RedactRules = of(RedactConfig())

        /** Las palabras de un nombre: `documentNumber`, `document_number`, `N° de documento`. */
        private val WORD = Regex("""\p{Lu}+(?!\p{Ll})|\p{Lu}?\p{Ll}+|\d+""")
        private const val MAX_KEY_WORDS = 3

        /** Nombran una clave sin llevar su valor: `forgot_password_button`, `emailLabel`. */
        private val NOT_FIELDS = setOf("button", "btn", "label", "lbl", "title", "link", "icon", "ic", "image", "img", "error", "toggle", "forgot")
        private val ESCAPED = Regex("""\\+u([0-9A-Fa-f]{4})""")
        private val ACCENTS = Regex("""\p{M}+""")

        fun normalize(key: String): String {
            val written = if ('\\' in key) ESCAPED.replace(key) { it.groupValues[1].toInt(16).toChar().toString() } else key
            val plain = if (written.all { it.code < 0x80 }) written else ACCENTS.replace(Normalizer.normalize(written, Normalizer.Form.NFD), "")
            return plain.lowercase().filter { it.isLetterOrDigit() }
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
    )

    fun of(preset: RedactPreset): Preset = when (preset) {
        RedactPreset.BASE -> BASE
        RedactPreset.PII -> PII
        RedactPreset.PAYMENTS -> PAYMENTS
    }

    private val BASE = Preset(
        headers = listOf("Authorization", "Proxy-Authorization", "Cookie", "Set-Cookie", "X-Api-Key", "X-Auth-Token"),
        keys = listOf(
            "password", "passwd", "newPassword", "oldPassword", "currentPassword", "confirmPassword", "passwordConfirmation", "pin", "otp", "token", "accessToken", "refreshToken", "idToken", "authToken",
            "sessionToken", "secret", "clientSecret", "apiKey",
        ),
        patterns = listOf(TextPattern.PRIVATE_KEY, TextPattern.BEARER, TextPattern.JWT),
    )

    private val PII = Preset(
        headers = emptyList(),
        keys = listOf(
            "email", "phone", "phoneNumber", "mobilePhone", "cellphone", "document", "documentNumber", "dni", "ssn",
            "birthDate", "dateOfBirth",
        ),
        patterns = listOf(TextPattern.EMAIL),
    )

    private val PAYMENTS = Preset(
        headers = emptyList(),
        keys = listOf("cardNumber", "pan", "cvv", "cvc", "securityCode", "expirationDate", "expiryDate"),
        lastFour = listOf("cardNumber", "pan"),
        patterns = listOf(TextPattern.CARD),
    )
}
