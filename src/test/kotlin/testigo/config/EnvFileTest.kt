package testigo.config

import testigo.TestigoException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class EnvFileTest {

    @Test
    fun `avisa que Maestro ejecuta un valor con una expresion, sin mostrarlo`() {
        val warnings = EnvFile.evaluated(mapOf("CLAVE" to "ab\${cd}ef", "OTRA" to "a\\\${b}", "PRECIO" to "\$5"))

        assertEquals(1, warnings.size)
        assertTrue("`CLAVE`" in warnings.single() && "escribe \\\${ en vez de \${" in warnings.single() && "cd" !in warnings.single(), warnings.single())
    }

    @Test
    fun `lee KEY=VALOR con comentarios, export y comillas`() {
        val env = EnvFile.parse(
            """
            # usuarios de prueba
            USER=qa@example.com

            export PASSWORD="con espacios"
            TOKEN='abc=123'
            """.trimIndent(),
            ".env.testigo",
        )

        assertEquals(mapOf("USER" to "qa@example.com", "PASSWORD" to "con espacios", "TOKEN" to "abc=123"), env)
    }

    @Test
    fun `una linea invalida es un error que no muestra el valor`() {
        val error = assertThrows<TestigoException> { EnvFile.parse("USER=ok\nesto-no-es-valido secreto\n", ".env.testigo") }

        assertTrue(error.message!!.contains("línea 2"))
        assertFalse(error.message!!.contains("secreto"))
    }

    @Test
    fun `un comentario despues de un valor entre comillas no es parte del valor`() {
        val env = EnvFile.parse(
            """
            PASSWORD="abc" # la de qa
            TOKEN='x#y'   #otro
            CON_COMILLA="a"b
            """.trimIndent(),
            ".env.testigo",
        )

        assertEquals("abc", env["PASSWORD"])
        assertEquals("x#y", env["TOKEN"])
        assertEquals("\"a\"b", env["CON_COMILLA"], "si no se entiende, queda como está")
    }

    @Test
    fun `sin comillas el valor queda entero, con un aviso que no lo muestra`() {
        val text = "USER=qa\nPASSWORD=abc # la de qa\nCOLOR=#fff\nURL=http://x/#ancla\n"

        assertEquals("abc # la de qa", EnvFile.parse(text, ".env.testigo")["PASSWORD"], "un # puede ser de la contraseña")
        val warnings = EnvFile.warnings(text, ".env.testigo")
        assertEquals(1, warnings.size, warnings.toString())
        assertTrue(warnings.single().contains("línea 2"), warnings.single())
        assertFalse(warnings.single().contains("abc") || warnings.single().contains("la de qa"), warnings.single())
    }

    @Test
    fun `avisa de un comentario tras un valor vacio y respeta las comillas de adentro`() {
        assertEquals(1, EnvFile.warnings("USER= # pendiente\n", ".env.testigo").size)
        assertEquals("say \"hi\" # now", EnvFile.parse("P=\"say \"hi\" # now\"\n", ".env.testigo")["P"])
    }

    @Test
    fun `avisa de una comilla que no cierra, que queda en el valor`() {
        val text = "USER=\"qa@example.com\"\nPASSWORD=\"abc\nTOKEN='x'y\nPIN='1''2'\n"

        assertEquals("\"abc", EnvFile.parse(text, ".env.testigo")["PASSWORD"])
        val warnings = EnvFile.warnings(text, ".env.testigo")
        assertEquals(listOf("línea 2", "línea 3"), warnings.map { it.substringAfter(", ").substringBefore(":") }, warnings.toString())
        assertTrue(warnings.first().contains("comillas"), warnings.first())
        assertFalse(warnings.any { it.contains("abc") }, warnings.toString())
    }

    @Test
    fun `avisa de una variable repetida y dice cual vale`() {
        val text = "\uFEFFUSER=uno\nPASSWORD=x\nexport USER=dos\n"

        assertEquals("dos", EnvFile.parse(text, ".env.testigo")["USER"])
        assertEquals(
            listOf(".env.testigo, línea 3: USER ya estaba en la línea 1. Vale la de la línea 3."),
            EnvFile.warnings(text, ".env.testigo"),
        )
    }

    @Test
    fun `un archivo guardado con BOM se lee igual`() {
        assertEquals(mapOf("USER" to "qa"), EnvFile.parse("\uFEFFUSER=qa\n", ".env.testigo"))
    }
}
