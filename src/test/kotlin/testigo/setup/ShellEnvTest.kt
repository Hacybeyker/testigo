package testigo.setup

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText

class ShellEnvTest {

    @TempDir
    lateinit var tmp: Path

    private val home get() = tmp.resolve("home").also { it.toFile().mkdirs() }

    @Test
    fun `elige el archivo de inicio de cada terminal`() {
        val state = home.resolve(".testigo")
        fun detect(shell: String, os: String = "Mac OS X", extra: Map<String, String> = emptyMap()) =
            ShellEnv.detect(mapOf("SHELL" to shell) + extra, home, state, os)

        assertEquals(ShellProfile(ShellKind.ZSH, home.resolve(".zshrc"), state.resolve("env.sh")), detect("/bin/zsh"))
        assertEquals(tmp.resolve("zdot/.zshrc"), detect("/bin/zsh", extra = mapOf("ZDOTDIR" to tmp.resolve("zdot").toString())).profile)
        assertEquals(home.resolve(".bash_profile"), detect("/bin/bash").profile)
        assertEquals(home.resolve(".bashrc"), detect("/bin/bash", os = "Linux").profile)
        assertEquals(ShellProfile(ShellKind.FISH, null, home.resolve(".config/fish/conf.d/testigo.fish")), detect("/usr/local/bin/fish"))
        assertEquals(home.resolve(".profile"), detect("/bin/ksh").profile)
        listOf("/bin/tcsh", "/usr/bin/nu", "/usr/bin/pwsh").forEach { assertEquals(ShellProfile(ShellKind.SH, null, state.resolve("env.sh")), detect(it)) }

        // En macOS, si el usuario ya usa ~/.profile, crear ~/.bash_profile haría que bash lo deje de leer.
        home.resolve(".profile").writeText("export X=1\n")
        assertEquals(home.resolve(".profile"), detect("/bin/bash").profile)
    }

    @Test
    fun `el entorno usa HOME, no repite carpetas en el PATH y marca lo que maneja`() {
        val entries = listOf(
            EnvEntry.Variable("JAVA_HOME", "${home}/.testigo/jdk/current"),
            EnvEntry.Variable("MAESTRO_CLI_NO_ANALYTICS", "1", "MAESTRO_*"),
            EnvEntry.PathDir(home.resolve(".maestro/bin"), ShellEnv.TAG_MAESTRO, "maestro en el PATH"),
            EnvEntry.PathDir(Path.of("/opt/herramientas/testigo 0.1.0/bin"), ShellEnv.TAG_TESTIGO, "testigo en el PATH"),
        )

        val text = ShellEnv.render(ShellKind.ZSH, entries, home, home.resolve(".zshrc"))

        assertEquals(
            """
            |# Entorno de testigo. Lo genera `testigo setup`: no lo edites a mano, vuelve a ejecutar testigo setup para cambiarlo.
            |# Solo variables de tu usuario, sin root. Lo carga ~/.zshrc.
            |export JAVA_HOME="${'$'}HOME/.testigo/jdk/current"
            |# Maestro sin analytics ni consultas a sus servidores, también cuando lo usas fuera de testigo.
            |export MAESTRO_CLI_NO_ANALYTICS="1"
            |testigo_path_add () { case ":${'$'}PATH:" in *":${'$'}1:"*) ;; *) PATH="${'$'}1:${'$'}PATH" ;; esac ; }
            |testigo_path_add "${'$'}HOME/.maestro/bin"    # maestro
            |testigo_path_add "/opt/herramientas/testigo 0.1.0/bin"    # testigo
            |unset -f testigo_path_add
            |export PATH
            |
            """.trimMargin(),
            text,
        )
        assertEquals(setOf("JAVA_HOME", "MAESTRO_CLI_NO_ANALYTICS", "PATH:maestro", "PATH:testigo"), ShellEnv.managed(text))
        assertEquals("\"\\${'$'}(rm -rf x)\\\"\"", ShellEnv.shQuote("$(rm -rf x)\"", home), "nada se ejecuta al cargarlo")

        val fish = ShellEnv.render(ShellKind.FISH, entries, home, null)
        assertTrue("set -gx JAVA_HOME \"${'$'}HOME/.testigo/jdk/current\"" in fish, fish)
        assertTrue("contains -- \"${'$'}HOME/.maestro/bin\" ${'$'}PATH; or set -gx PATH \"${'$'}HOME/.maestro/bin\" ${'$'}PATH    # maestro" in fish, fish)
        assertEquals(setOf("JAVA_HOME", "MAESTRO_CLI_NO_ANALYTICS", "PATH:maestro", "PATH:testigo"), ShellEnv.managed(fish))
    }

    @Test
    fun `el entorno carga el autocompletado solo en una terminal interactiva, y no falla en un sh`() {
        val completions = home.resolve(".testigo/cli/current/completions").also { it.toFile().mkdirs() }
        completions.resolve("testigo.bash").writeText("echo cargado bash\n")
        completions.resolve("testigo.zsh").writeText("echo cargado zsh\n")
        val envSh = home.resolve("env.sh")
        envSh.writeText(ShellEnv.render(ShellKind.ZSH, emptyList(), home, null, completions))

        fun load(vararg command: String): String {
            val process = ProcessBuilder(*command).redirectErrorStream(true).also { it.environment()["HOME"] = home.toString() }.start()
            process.outputStream.close()
            return process.inputStream.bufferedReader().readText().trim()
        }
        assertTrue("cargado bash" in load("bash", "--norc", "-i", "-c", "set -u; . '$envSh'"))
        assertEquals("", load("bash", "-c", "set -u; . '$envSh'"), "un script no lo necesita")
        assertEquals("", load("sh", "-c", ". '$envSh'"))
        if (Path.of("/bin/zsh").toFile().canExecute()) {
            // Sin compinit, zsh no tiene autocompletado: cargarlo desde aquí haría más lenta cada terminal.
            assertTrue("cargado" !in load("/bin/zsh", "-f", "-i", "-c", ". '$envSh'"))
            assertTrue("cargado zsh" in load("/bin/zsh", "-f", "-i", "-c", "compdef () { :; }; . '$envSh'"))
        }

        assertFalse("completions" in ShellEnv.render(ShellKind.FISH, emptyList(), home, null, completions))
        assertFalse("completions" in ShellEnv.render(ShellKind.SH, emptyList(), home, null), "sin la carpeta, no la nombra")
    }

    @Test
    fun `el bloque del perfil se agrega una vez y se actualiza en su lugar`() {
        val block = ShellEnv.block(home.resolve(".testigo/env.sh"), home)
        assertEquals(
            "# >>> testigo >>>\n# Lo agregó `testigo setup`: carga el entorno de testigo (Java, Maestro, Android SDK y el comando testigo). Sin root.\n" +
                "[ -f \"${'$'}HOME/.testigo/env.sh\" ] && . \"${'$'}HOME/.testigo/env.sh\"\n# <<< testigo <<<",
            block,
        )

        val original = "export PATH=\"/opt/homebrew/bin:\$PATH\"\nalias ll='ls -l'"
        val once = ShellEnv.upsert(original, block)
        assertEquals("$original\n\n$block\n", once)
        assertEquals(once, ShellEnv.upsert(once, block), "volver a ejecutar setup no duplica el bloque")

        val other = ShellEnv.block(tmp.resolve("otro/env.sh"), home)
        val moved = ShellEnv.upsert("$once# mío\n", other)
        assertEquals("$original\n\n$other\n# mío\n", moved, "lo de después del bloque se conserva")
        assertEquals("$block\n", ShellEnv.upsert(null, block))
    }

    @Test
    fun `si a un bloque le falta la marca final no se lleva lo que sigue`() {
        val block = ShellEnv.block(home.resolve(".testigo/env.sh"), home)
        val open = "${block.removeSuffix(ShellEnv.END)}alias dos=2\n"

        val once = ShellEnv.upsert(open, block)
        val moved = ShellEnv.upsert(once, ShellEnv.block(tmp.resolve("otro/env.sh"), home))

        assertTrue(once.startsWith(open), once)
        assertTrue(moved.startsWith(open), moved)
        assertEquals(once, ShellEnv.upsert(once, block))
        assertEquals("${ShellEnv.END}\n\n$block\n", ShellEnv.upsert("${ShellEnv.END}\n", block), "un final suelto no es un bloque")
    }

    @Test
    fun `un bloque comentado o que carga otra carpeta no cuenta`() {
        val block = ShellEnv.block(home.resolve(".testigo/env.sh"), home)

        assertTrue(ShellEnv.hasBlock("alias a=b\n$block\n", block))
        listOf(null, "alias a=b\n", block.replace("[ -f", "# [ -f"), ShellEnv.block(tmp.resolve("otro/env.sh"), home)).forEach {
            assertFalse(ShellEnv.hasBlock(it, block), "$it")
        }
    }

    @Test
    fun `cada terminal dice cómo cargar su perfil`() {
        fun detect(shell: String) = ShellEnv.detect(mapOf("SHELL" to shell), home, home.resolve(".testigo"), "Linux")

        assertEquals("source ~/.zshrc", ShellEnv.loadCommand(detect("/bin/zsh"), home))
        assertEquals(". ~/.profile", ShellEnv.loadCommand(detect("/bin/dash"), home), "en un sh, source no existe")
        val reads = listOf("/bin/zsh", "/bin/sh", "/bin/dash", "/bin/ksh", "", "/bin/tcsh", "/usr/bin/nu", "/usr/bin/pwsh")
            .associateWith { ShellEnv.readsProfile(detect(it).kind, mapOf("SHELL" to it)) }
        assertEquals(setOf("/bin/tcsh", "/usr/bin/nu", "/usr/bin/pwsh"), reads.filterValues { !it }.keys)
    }
}
