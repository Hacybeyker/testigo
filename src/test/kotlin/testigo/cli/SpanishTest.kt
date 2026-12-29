package testigo.cli

import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.output.Localization
import com.github.ajalt.clikt.testing.test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier

class SpanishTest {

    private fun output(vararg args: String) =
        TestigoCommand().subcommands(InitCommand(), ListCommand(), RunCommand()).test(listOf(*args), width = 100).output

    @Test
    fun `ningun mensaje de Clikt queda en ingles, tampoco uno que agregue otra version`() {
        val english = object : Localization {}
        val samples = mapOf<Class<*>, List<Any>>(
            String::class.java to listOf("x"),
            Int::class.java to listOf(0, 1, 2),
            List::class.java to listOf(listOf("a"), listOf("a", "b")),
        )
        // Los scripts buscan «Error:» al principio de la línea.
        val same = setOf("usageError")

        val untranslated = Localization::class.java.methods.filter { it.name !in same && !Modifier.isStatic(it.modifiers) }.flatMap { method ->
            val calls = method.parameterTypes.fold(listOf(emptyList<Any>())) { calls, type -> calls.flatMap { call -> samples.getValue(type).map { call + it } } }
            calls.filter { method.invoke(english, *it.toTypedArray()) == method.invoke(Spanish, *it.toTypedArray()) }.map { method.name + it }
        }

        assertEquals(emptyList<String>(), untranslated)
    }

    @Test
    fun `los errores de uso dicen que paso y que escribir`() {
        val typo = output("run", "--recrod")
        assertTrue("Uso: testigo run [<opciones>]" in typo, typo)
        assertTrue("Error: no existe la opción --recrod. ¿Querías escribir --record, --no-record o --redact?" in typo, typo)
        assertTrue("Error: valor inválido para --profile: «x» no es una opción. Elige smoke, dev o evidencia." in output("run", "--profile", "x"), output("run", "--profile", "x"))
        assertTrue("Error: valor inválido para --repeat: «dos» no es un número entero." in output("run", "--repeat", "dos"), output("run", "--repeat", "dos"))
        assertTrue("Error: a --app le falta su valor." in output("run", "--app"), output("run", "--app"))
        assertTrue("Error: sobra «b». Cada opción lleva un solo valor; para dar más, repítela: --flows a --flows b." in output("run", "--flows", "a", "b"), output("run", "--flows", "a", "b"))
        assertTrue("Error: no existe el comando rum. ¿Querías escribir run?" in output("rum"), output("rum"))
    }

    @Test
    fun `la ayuda sale entera en espanol`() {
        val help = output("run", "--help") + output("--help")

        listOf("Opciones:", "Comandos:", "<ruta>", "<texto>", "Muestra esta ayuda y termina.", "Muestra la versión y termina.").forEach {
            assertTrue(it in help, "$it en:\n$help")
        }
        assertFalse(Regex("\\b(Show|Usage|Options|Commands|path|text|value)\\b").containsMatchIn(help), help)
    }
}
