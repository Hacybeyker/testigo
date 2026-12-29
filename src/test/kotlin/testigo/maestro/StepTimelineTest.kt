package testigo.maestro

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class StepTimelineTest {

    private val steps = StepTimeline.parse(CommandsFixture.JSON)

    @Test
    fun `los avisos de la grabacion no son pasos del flow`() {
        fun script(url: String, sequence: Int) =
            """{"command":{"evalScriptCommand":{"scriptString":"${'$'}{http.get('$url')}"}},"metadata":{"timestamp":1,"sequenceNumber":$sequence}}"""

        val parsed = StepTimeline.parse("[${script("http://127.0.0.1:5/start?token=ab", 1)},${script("http://localhost:8080/datos", 2)}]")

        assertEquals(listOf(2), parsed.map { it.sequence })
    }

    @Test
    fun `lee los pasos del flow y deja fuera los que agrega Maestro`() {
        assertEquals(listOf(2, 3, 4, 5, 6, 7, 8), steps.map { it.sequence })
        assertEquals(
            listOf("launchApp", "runFlow", "inputText", "tapOn", "back", "extendedWaitUntil", "assertNotVisible"),
            steps.map { it.command },
        )
        assertEquals(listOf(0, 0, 1, 1, 1, 0, 0), steps.map { it.depth })
    }

    @Test
    fun `cada paso trae su hora, su duracion, su estado y su label`() {
        val tap = steps.single { it.command == "tapOn" }

        assertEquals(3400L, tap.startMs)
        assertEquals(11400L, tap.endMs)
        assertEquals("confirmar", tap.label)
        assertEquals("COMPLETED", tap.status)
        assertEquals("FAILED", steps.last().status)
    }

    @Test
    fun `el detalle es el selector, el subflow o la captura, y nunca el texto que se escribe`() {
        assertEquals("\"Ingresar\"", steps.single { it.command == "tapOn" }.detail)
        assertEquals("id=home_root", steps.single { it.command == "extendedWaitUntil" }.detail)
        assertEquals("\"Cargando\"", steps.single { it.command == "assertNotVisible" }.detail)
        assertEquals("login.yaml", steps.single { it.command == "runFlow" }.detail)
        assertNull(steps.single { it.command == "inputText" }.detail, "el texto de inputText puede ser una clave")
        assertTrue(steps.none { "Secreto123" in it.toString() })
    }

    /** Las claves y los campos son los de un `commands.json` de Maestro 2.11.0. */
    @Test
    fun `cada paso se llama como se escribe en el YAML`() {
        mapOf(
            """"tapOnElement":{"selector":{"textRegex":"Hola"},"longPress":false,"repeat":{"repeat":2,"delay":100}}""" to "doubleTapOn \"Hola\"",
            """"tapOnElement":{"selector":{"textRegex":"Hola"},"longPress":true}""" to "longPressOn \"Hola\"",
            """"tapOnElement":{"selector":{"textRegex":"Hola"},"longPress":false,"repeat":{"repeat":3,"delay":100}}""" to "tapOn \"Hola\"",
            """"tapOnPointV2Command":{"point":"50%,50%","longPress":false}""" to "tapOn 50%,50%",
            """"tapOnPointV2Command":{"point":"10,20","longPress":true}""" to "longPressOn 10,20",
            """"copyTextCommand":{"selector":{"idRegex":"total"}}""" to "copyTextFrom id=total",
            """"assertConditionCommand":{"condition":{"scriptCondition":"${'$'}{1 == 1}"}}""" to "assertTrue null",
            """"inputRandomTextCommand":{"inputType":"TEXT_EMAIL_ADDRESS","length":8}""" to "inputRandomEmail null",
            """"inputRandomTextCommand":{"inputType":"NUMBER","length":8}""" to "inputRandomNumber null",
            """"inputRandomTextCommand":{"inputType":"TEXT","length":8}""" to "inputRandomText null",
            """"scrollUntilVisible":{"selector":{"textRegex":"Hola"}}""" to "scrollUntilVisible \"Hola\"",
        ).forEach { (command, expected) ->
            val step = StepTimeline.parse("""[{"command":{$command},"metadata":{"timestamp":1,"sequenceNumber":1}}]""").single()
            assertEquals(expected, "${step.command} ${step.detail}")
        }
    }

    @Test
    fun `un archivo que no es de Maestro 2 da una lista vacia`() {
        assertTrue(StepTimeline.parse("{}").isEmpty())
        assertTrue(StepTimeline.parse("no es json").isEmpty())
        assertTrue(StepTimeline.parse("[]").isEmpty())
    }
}
