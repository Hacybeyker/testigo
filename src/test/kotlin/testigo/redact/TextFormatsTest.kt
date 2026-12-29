package testigo.redact

import testigo.config.RedactConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Cómo quedan los datos en un log de verdad: un texto y cómo tiene que salir. */
class TextFormatsTest {
    private val all = Redactor(RedactRules.DEFAULT)

    /** Cada texto sale como se espera, y el leak scan ve el original y no ve nada en el resultado. */
    private fun check(vararg cases: Pair<String, String>, redactor: Redactor = all) {
        cases.forEach { (text, expected) ->
            assertEquals(expected, redactor.text(text))
            if (text != expected) assertTrue(redactor.leaks(text).isNotEmpty(), "el leak scan no ve: $text")
            assertEquals(emptyList<Finding>(), redactor.leaks(expected), expected)
        }
    }

    @Test
    fun `un numero escrito en grupos se enmascara entero, tambien si su clave esta declarada`() {
        check(
            "D Pago: cardNumber: 4111 1111 1111 1111" to "D Pago: cardNumber: ***1111",
            "D Pago: cardNumber: 4111 1111 1111 1112" to "D Pago: cardNumber: ***1112",
            "D Perfil: phone: +51 987 654 321" to "D Perfil: phone: ***",
            "D Perfil: phone: (01) 555 1234, activo" to "D Perfil: phone: ***, activo",
            "[password] => Secreta1" to "[password] => ***",
            "D Perfil: phone=987 654 321 user=qa" to "D Perfil: phone=*** user=qa",
            "D Login: otp: 123456 10:00:01" to "D Login: otp: *** 10:00:01",
        )
    }

    @Test
    fun `una contrasena con espacios se enmascara hasta el campo siguiente`() {
        check(
            // Así registra Android un insert que falla: el toString() de ContentValues.
            "E SQLiteDatabase: Error inserting password=mi clave larga user=qa" to "E SQLiteDatabase: Error inserting password=*** user=qa",
            "I okhttp.OkHttpClient: <-- 200 https://api.test/login?password=abc (123ms, 45-byte body)" to
                "I okhttp.OkHttpClient: <-- 200 https://api.test/login?password=*** (123ms, 45-byte body)",
        )
    }

    @Test
    fun `las tarjetas de la region y otros separadores`() {
        check(
            "elo 5066991111111118" to "elo ***1118",
            "elo 6362970000457013" to "elo ***7013",
            "hiper 6370950000000005" to "hiper ***0005",
            "hipercard 6062828888666688" to "hipercard ***6688",
            "maestro 6771798021000008" to "maestro ***0008",
            "naranja 5895626746595650" to "naranja ***5650",
            "carnet 5062541600005232" to "carnet ***5232",
            "visa 4111.1111.1111.1111" to "visa ***1111",
            "visa 4111\u00a01111\u00a01111\u00a01111" to "visa ***1111",
            "visa 4111  1111  1111  1111" to "visa ***1111",
            "number=4111+1111+1111+1111" to "number=***1111",
            "id 5012345678901234 6012345678901234" to "id 5012345678901234 6012345678901234",
        )
    }

    @Test
    fun `una clave propia con tilde, con ene o con guion bajo al inicio`() {
        val own = Redactor(RedactRules.of(RedactConfig(jsonKeys = listOf("contraseña", "teléfono", "número_póliza"))))

        check(
            """D Http: {"contraseña":"Secreta1","ok":true}""" to """D Http: {"contraseña":"***","ok":true}""",
            "D Login: Login(user=qa, contraseña=mi clave, teléfono=987654321)" to "D Login: Login(user=qa, contraseña=***, teléfono=***)",
            "D Login: teléfono: 987654321 listo" to "D Login: teléfono: *** listo",
            // Sin tildes es la misma clave: un backend las quita, un equipo escribe `redact.json_keys` con ellas.
            """{"contrasena":"Secreta1","NumeroPoliza":"88-1"}""" to """{"contrasena":"***","NumeroPoliza":"***"}""",
            // Como lo escribe PHP.
            """D Http: {"contrase\u00f1a":"Secreta1"}""" to """D Http: {"contrase\u00f1a":"***"}""",
            """D Http: {\"contrase\\u00f1a\":\"Secreta1\"}""" to """D Http: {\"contrase\\u00f1a\":\"***\"}""",
            "<login><contraseña>Secreta1</contraseña></login>" to "<login><contraseña>***</contraseña></login>",
            "D Form: _token=op4c0dfg&año=2026" to "D Form: _token=***&año=2026",
            redactor = own,
        )
    }

    @Test
    fun `los pares de nombre y valor, en un JSON y dentro de un log`() {
        check(
            """{"key":"password","value":"Secreta1"}""" to """{"key":"password","value":"***"}""",
            """{"id":"email","label":"Correo","value":"qa.uno"}""" to """{"id":"email","label":"Correo","value":"***"}""",
            """[{"Name":"X-Api-Key","Value":"op4c0"},{"Name":"Accept","Value":"json"}]""" to
                """[{"Name":"X-Api-Key","Value":"***"},{"Name":"Accept","Value":"json"}]""",
            // El FormData de React Native.
            """{"_parts":[["password","Secreta1"],["lang","es"]]}""" to """{"_parts":[["password","***"],["lang","es"]]}""",
            """D Http: body {"name":"password","value":"Secreta1","ok":true}""" to """D Http: body {"name":"password","value":"***","ok":true}""",
            """D Http: {\"name\":\"password\", \"value\":\"Secreta1\"}""" to """D Http: {\"name\":\"password\", \"value\":\"***\"}""",
            """D Rn: {"_parts":[["password","Secreta1"],["lang","es"]]}""" to """D Rn: {"_parts":[["password","***"],["lang","es"]]}""",
            "D Http: Header(name=Authorization, value=Bearer op4c0)" to "D Http: Header(name=Authorization, value=***)",
            """{"obligatorios":["email","phone"],"campo":{"name":"password","type":"text"}}""" to
                """{"obligatorios":["email","phone"],"campo":{"name":"password","type":"text"}}""",
        )
    }

    @Test
    fun `un objeto de Dart o de JavaScript, con su valor hasta el campo siguiente`() {
        check(
            "I flutter: {user: qa, password: mi clave larga, lang: es}" to "I flutter: {user: qa, password: ***, lang: es}",
            "I flutter: {password: mi clave larga}" to "I flutter: {password: ***}",
        )
    }

    @Test
    fun `lo que se escribio en un campo queda enmascarado en la jerarquia de la pantalla`() {
        fun node(attributes: String) = """{"attributes":{$attributes},"children":[]}"""
        check(
            node(""""text":"45678912","resource-id":"com.app:id/document_number","class":"android.widget.EditText"""") to
                node(""""text":"***","resource-id":"com.app:id/document_number","class":"android.widget.EditText""""),
            node(""""hintText":"Ingresa tu DNI","text":"45678912","accessibilityText":"45678912"""") to
                node(""""hintText":"Ingresa tu DNI","text":"***","accessibilityText":"***""""),
            node(""""resource-id":"com.app:id/etPhoneNumber","text":"987654321"""") to node(""""resource-id":"com.app:id/etPhoneNumber","text":"***""""),
            node(""""resource-id":"password_input","text":"Secreta1"""") to node(""""resource-id":"password_input","text":"***""""),
            // Un campo vacío muestra su ayuda, y un botón que nombra una clave no la lleva.
            node(""""hintText":"DNI","text":"DNI"""") to node(""""hintText":"DNI","text":"DNI""""),
            node(""""resource-id":"com.app:id/forgot_password_button","text":"Olvidé mi clave"""") to
                node(""""resource-id":"com.app:id/forgot_password_button","text":"Olvidé mi clave""""),
            node(""""resource-id":"com.app:id/title","text":"Bienvenido"""") to node(""""resource-id":"com.app:id/title","text":"Bienvenido""""),
        )
    }

    @Test
    fun `un valor con forma de etiqueta, o dentro de una`() {
        check(
            "D Login: password=<abc>" to "D Login: password=***",
            "D Login: password=<abc>9 listo" to "D Login: password=*** listo",
            "D Login: password: <b>abc</b> ok" to "D Login: password: <b>***</b> ok",
            "D Login: password: <valor>abc</valor>" to "D Login: password: <valor>***</valor>",
            """D Web: <span>PIN: <strong class="x">1234</strong></span>""" to """D Web: <span>PIN: <strong class="x">***</strong></span>""",
            """D Web: <p>Password: <input type="text"></p>""" to """D Web: <p>Password: <input type="text"></p>""",
            "D Web: <b>Password:</b> <br> </p>" to "D Web: <b>Password:</b> <br> </p>",
        )
    }

    @Test
    fun `otras formas de escribir una clave y su valor`() {
        check(
            "'password' => 'Secreta1'" to "'password' => '***'",
            "D Pago: expirationDate: 12 / 29 ok" to "D Pago: expirationDate: *** ok",
            "D Perfil: birthDate: 1 de enero de 1990" to "D Perfil: birthDate: ***",
            // El toString() de protobuf.
            """D Grpc: document { number: "45678912" } ok""" to """D Grpc: document *** ok""",
            "D OkHttp: Cookies: [SESSION=op4c0; path=/]" to "D OkHttp: Cookies: ***",
            "D App: password:: Secreta1 ok" to "D App: password:: *** ok",
            """{"cvn":"737"}""" to """{"cvn":"***"}""",
        )
    }

    @Test
    fun `el Request de OkHttp conserva los headers que siguen al que se enmascara`() {
        check(
            "D Http: Request{method=GET, url=https://a.test/b, headers=[Authorization:Basic cWE6eA==, X-Trace:t-1], tags={}} en 120 ms" to
                "D Http: Request{method=GET, url=https://a.test/b, headers=[Authorization:***, X-Trace:t-1], tags={}} en 120 ms",
            "D Http: headers=[Cookie:a=1; b=2]" to "D Http: headers=[Cookie:***]",
        )
    }
}
