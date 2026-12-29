package testigo.cli

import testigo.ExitCode
import testigo.android.AndroidSdk
import testigo.setup.SDK_LICENSE
import testigo.setup.androidCliWrapper
import testigo.setup.CommandLineTools
import testigo.setup.FakeFetcher
import testigo.setup.FakeSetupShell
import testigo.process.CommandResult
import testigo.setup.Machine
import testigo.setup.zipWith
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

class SetupFlowTest {

    @TempDir
    lateinit var tmp: Path

    private val home get() = tmp.resolve("home")
    private val jdk get() = home.resolve(".testigo/jdk/current")
    private val output = mutableListOf<String>()

    private class FakeAsker(private val many: List<Int>?, private val confirm: Int?) : Asker {
        val asked = mutableListOf<String>()
        var offered: List<Choice> = emptyList()

        override fun one(title: String, choices: List<Choice>, cursor: Int): Int? = confirm.also { asked += title }

        override fun many(title: String, choices: List<Choice>): List<Int>? {
            asked += title
            offered = choices
            return many ?: return null
        }

        override fun text(title: String): String? = null

        override fun answered(label: String, value: String) = Unit
    }

    private val env get() = mapOf(
        "HOME" to home.toString(),
        "SHELL" to "/bin/zsh",
        "PATH" to "/usr/bin:/bin",
        "JAVA_HOME" to jdk.toString(),
        "TESTIGO_JAVA_FOUND" to jdk.toString(),
    )

    private fun flow(
        asker: Asker?,
        shell: FakeSetupShell = FakeSetupShell(),
        extra: Map<String, String> = emptyMap(),
        wantedError: String? = null,
    ): SetupFlow {
        val maestro = zipWith(tmp.resolve("zips/maestro.zip"), mapOf("maestro/bin/maestro" to ("#!/bin/sh\n" to "rwxr-xr-x"), "maestro/lib/m.jar" to ("jar" to null)))
        val tools = zipWith(tmp.resolve("zips/cmdline.zip"), mapOf("cmdline-tools/bin/sdkmanager" to ("#!/bin/sh\n" to "rwxr-xr-x")))
        val download = CommandLineTools.download("Mac OS X", "aarch64")!!
        return SetupFlow(
            inspect = {
                Machine.inspect(
                    env = env + extra, osName = "Mac OS X", arch = "aarch64", home = home, javaVersion = "21.0.12.1", javaHomeProperty = jdk,
                    appHome = tmp.resolve("testigo-0.1.0"), maestroVersion = { "2.14.0" }, tools = { _, _ -> CommandResult(0, "", "") },
                    wantedError = wantedError,
                )
            },
            asker = asker,
            out = { output += it },
            fetcher = FakeFetcher(mapOf("cli-2.14.0/maestro.zip" to maestro, download.fileName to tools)),
            shell = shell,
            maestroVersion = { "2.14.0" },
        )
    }

    @Test
    fun `revisa sin cambiar nada y termina con 2 si falta algo`() {
        val code = flow(asker = null).run(SetupMode.CHECK)

        assertEquals(ExitCode.ENVIRONMENT, code)
        val text = output.joinToString("\n")
        assertTrue("Pendiente:" in text, text)
        assertTrue("  · Maestro: 2.14.0 · descarga 350 MB de github.com a ~/.maestro" in text, text)
        assertFalse(home.resolve(".maestro").exists() || home.resolve(".zshrc").exists() || home.resolve(".testigo/env.sh").exists())
    }

    @Test
    fun `instala lo elegido tras confirmar y deja la terminal configurada sin root`() {
        home.createDirectories().resolve(".zshrc").writeText("alias ll='ls -l'\n")
        val asker = FakeAsker(many = listOf(0, 1, 2, 3), confirm = 0)
        val shell = FakeSetupShell()

        val code = flow(asker, shell).run(SetupMode.INTERACTIVE)

        assertEquals(ExitCode.OK, code, output.joinToString("\n"))
        assertEquals(listOf("Qué hago en esta máquina", "¿Sigo?"), asker.asked)
        assertTrue(asker.offered.all { it.selected }, "todo viene marcado")
        assertTrue(home.resolve(".maestro/bin/maestro").exists())
        assertTrue(home.resolve("Library/Android/sdk/platform-tools/adb").exists())
        assertTrue(home.resolve("Library/Android/sdk/build-tools/36.0.0/aapt2").exists())
        assertTrue(home.resolve(".android/debug.keystore").exists())

        val envSh = home.resolve(".testigo/env.sh").readText()
        listOf(
            "export JAVA_HOME=\"\$HOME/.testigo/jdk/current\"",
            "export ANDROID_HOME=\"\$HOME/Library/Android/sdk\"",
            "export MAESTRO_CLI_NO_ANALYTICS=\"1\"",
            "testigo_path_add \"\$HOME/.maestro/bin\"    # maestro",
            "testigo_path_add \"\$HOME/Library/Android/sdk/platform-tools\"    # adb",
            "testigo_path_add \"${tmp.resolve("testigo-0.1.0/bin")}\"    # testigo",
        ).forEach { assertTrue(it in envSh, "$it\n---\n$envSh") }
        assertEquals("alias ll='ls -l'\n\n# >>> testigo >>>", home.resolve(".zshrc").readText().lines().take(3).joinToString("\n"))
        assertEquals("alias ll='ls -l'\n", home.resolve(".zshrc.testigo-backup").readText())

        val text = output.joinToString("\n")
        assertTrue("Esto es lo que voy a hacer. Nada usa root ni sudo." in text)
        assertTrue("Abre una terminal nueva (o ejecuta: source ~/.zshrc)" in text, text)
        assertTrue("Siguiente: en la carpeta de tu suite, testigo init" in text)
        assertTrue(shell.interactive.any { (command, _) -> command.first().endsWith("sdkmanager") })
    }

    @Test
    fun `si sdkmanager ya no muestra la licencia, la pregunta testigo, y con --yes no la da por aceptada`() {
        val sdk = home.resolve("Library/Android/sdk")
        androidCliWrapper(sdk.resolve("cmdline-tools/latest/bin"))

        val alone = FakeSetupShell()
        assertEquals(ExitCode.ENVIRONMENT, flow(asker = null, shell = alone).run(SetupMode.YES))
        assertTrue(alone.interactive.isEmpty(), "con --yes no instala el SDK")
        assertTrue("Ejecuta testigo setup en una terminal" in output.joinToString("\n"), output.joinToString("\n"))
        assertTrue(home.resolve(".maestro/bin/maestro").exists(), "lo demás sí se hace")

        output.clear()
        val asker = FakeAsker(many = listOf(0), confirm = 0)
        val shell = FakeSetupShell()
        flow(asker, shell).run(SetupMode.INTERACTIVE)
        assertEquals("¿Aceptas la licencia del Android SDK?", asker.asked.last())
        assertTrue(SDK_LICENSE in output.joinToString("\n"), "muestra dónde leerla antes de preguntar")
        assertEquals("android", shell.interactive.single().first.first().substringAfterLast('/'))
        assertTrue(sdk.resolve("platform-tools/adb").exists())
    }

    @Test
    fun `en una terminal que no lee el perfil deja las variables y dice que hacer con ellas`() {
        flow(asker = null, extra = mapOf("SHELL" to "/bin/tcsh")).run(SetupMode.YES)

        val text = output.joinToString("\n")
        assertTrue(home.resolve(".testigo/env.sh").exists())
        assertFalse(home.resolve(".profile").exists())
        assertTrue("Tu terminal (tcsh) no carga ~/.testigo/env.sh: copia sus variables" in text, text)
        assertFalse("Abre una terminal nueva" in text, text)
    }

    @Test
    fun `responder que no o cancelar no cambia nada`() {
        assertEquals(ExitCode.OK, flow(FakeAsker(many = listOf(0, 1, 2, 3), confirm = 1)).run(SetupMode.INTERACTIVE))
        assertEquals(ExitCode.CANCELLED, flow(FakeAsker(many = null, confirm = 0)).run(SetupMode.INTERACTIVE))
        assertFalse(home.resolve(".maestro").exists() || home.resolve(".testigo/env.sh").exists() || home.resolve(".zshrc").exists())
    }

    @Test
    fun `si no puede tocar el perfil deja env sh y explica las alternativas sin root`() {
        // Un perfil que no se puede escribir (aquí, una carpeta: falla también como root).
        home.resolve(".zshrc").createDirectories()

        val code = flow(FakeAsker(many = listOf(3), confirm = 0)).run(SetupMode.INTERACTIVE)

        assertEquals(ExitCode.ENVIRONMENT, code)
        assertTrue(home.resolve(".testigo/env.sh").exists())
        val text = output.joinToString("\n")
        assertTrue("✖ No pude modificar ~/.zshrc" in text, text)
        assertTrue("cargar el entorno en cada terminal nueva: . ~/.testigo/env.sh" in text, text)
        assertTrue("testigo encuentra Java, Maestro y el SDK en sus carpetas por defecto" in text, text)
        assertFalse("Abre una terminal nueva" in text, "el perfil no quedó configurado")
    }

    @Test
    fun `la skill de Claude Code se ofrece sin marcar, --yes no la instala y elegida se copia`() {
        tmp.resolve("testigo-0.1.0/skills/testigo-flows").createDirectories().resolve("SKILL.md").writeText("---\nname: testigo-flows\n---\n")
        home.resolve(".claude").createDirectories()
        val skill = home.resolve(".claude/skills/testigo-flows/SKILL.md")

        val cancel = FakeAsker(many = null, confirm = 0)
        flow(cancel).run(SetupMode.INTERACTIVE)
        val index = cancel.offered.indexOfFirst { it.title.startsWith("Claude Code") }
        assertFalse(cancel.offered[index].selected, "es opcional: no viene marcada")
        assertTrue(cancel.offered.filterIndexed { i, _ -> i != index }.all { it.selected })

        flow(asker = null).run(SetupMode.YES)
        assertFalse(skill.exists(), "--yes hace lo pendiente, no lo opcional")

        output.clear()
        val pickSkill = object : Asker {
            override fun one(title: String, choices: List<Choice>, cursor: Int): Int? = 0

            override fun many(title: String, choices: List<Choice>): List<Int>? = listOf(choices.indexOfFirst { it.title.startsWith("Claude Code") })

            override fun text(title: String): String? = null

            override fun answered(label: String, value: String) = Unit
        }
        val code = flow(pickSkill).run(SetupMode.INTERACTIVE)
        assertEquals(ExitCode.OK, code, output.joinToString("\n"))
        assertTrue(skill.exists())
        assertTrue(output.any { "La skill testigo-flows queda lista" in it }, output.joinToString("\n"))
    }

    @Test
    fun `el perfil queda byte por byte igual fuera del bloque, y cada cambio deja su copia`() {
        val profile = home.createDirectories().resolve(".zshrc")
        val latin = "# a".toByteArray() + 0xF1.toByte() + "o\nbindkey \"".toByteArray() + 0xE1.toByte() + "\" up-line\n".toByteArray()
        profile.writeBytes(latin)

        flow(asker = null).run(SetupMode.YES)

        val first = profile.readBytes()
        assertArrayEquals(latin, first.copyOf(latin.size))
        assertTrue("Lo agregó `testigo setup`" in String(first), "el bloque va en UTF-8")
        assertArrayEquals(latin, home.resolve(".zshrc.testigo-backup").readBytes())

        output.clear()
        flow(asker = null).run(SetupMode.YES)
        assertArrayEquals(first, profile.readBytes(), "la segunda vez no cambia nada")

        // El usuario comentó la línea del bloque: no carga nada, así que hay que rehacerlo.
        val commented = String(first, Charsets.ISO_8859_1).replace("[ -f", "# [ -f").toByteArray(Charsets.ISO_8859_1)
        profile.writeBytes(commented)
        output.clear()
        flow(asker = null).run(SetupMode.YES)
        assertArrayEquals(first, profile.readBytes(), output.joinToString("\n"))
        assertArrayEquals(latin, home.resolve(".zshrc.testigo-backup").readBytes(), "la copia del original no se pisa")
        val copy = home.listDirectoryEntries(".zshrc.testigo-backup-*").single()
        assertArrayEquals(commented, copy.readBytes())
        assertTrue(output.any { "copia de como estaba en ~/${copy.fileName}" in it }, output.joinToString("\n"))
    }

    @Test
    fun `una carpeta donde no se puede escribir no impide hacer lo demás`() {
        home.createDirectories().resolve(".maestro").writeText("un archivo, no una carpeta")

        val code = flow(asker = null).run(SetupMode.YES)

        val text = output.joinToString("\n")
        assertEquals(ExitCode.ENVIRONMENT, code)
        assertTrue("✖ ~/.maestro: ya existe y no es una carpeta" in text, text)
        assertTrue(home.resolve(".android/debug.keystore").exists() && home.resolve(".testigo/env.sh").exists(), text)
    }

    @Test
    fun `con ANDROID_HOME vacía o a una carpeta que no existe usa el SDK que sí está`() {
        val sdk = home.resolve("Library/Android/sdk")
        sdk.resolve("platform-tools").createDirectories().resolve("adb").writeText("adb")
        sdk.resolve("build-tools/36.0.0").createDirectories().resolve("aapt2").writeText("aapt2")

        flow(asker = null, extra = mapOf("ANDROID_HOME" to "")).run(SetupMode.CHECK)
        assertTrue(output.any { Regex("✔ Android SDK +~/Library/Android/sdk\n") in it }, output.joinToString("\n"))

        output.clear()
        flow(asker = null, extra = mapOf("ANDROID_HOME" to "/no/existe")).run(SetupMode.CHECK)
        val text = output.joinToString("\n")
        assertTrue("~/Library/Android/sdk · tu ANDROID_HOME (/no/existe) no existe" in text, text)
        assertFalse("· Android SDK:" in text, "no ofrece instalar otro")
        listOf(mapOf("ANDROID_HOME" to ""), mapOf("ANDROID_HOME" to "/no/existe"), mapOf("ANDROID_SDK_ROOT" to "/no/existe")).forEach { env ->
            assertEquals(sdk.resolve("platform-tools/adb"), AndroidSdk.locate(env, home, "Mac OS X").adb, "run y doctor usan el mismo")
        }
    }

    @Test
    fun `si no puede leer qué Maestro pide testigo yaml, lo dice y no elige otro`() {
        val code = flow(asker = null, wantedError = "testigo.yaml, línea 3: Unknown property 'netwrok'").run(SetupMode.CHECK)

        val text = output.joinToString("\n")
        assertEquals(ExitCode.ENVIRONMENT, code)
        assertTrue("no sé qué versión pide esta carpeta: testigo.yaml, línea 3" in text, text)
        assertFalse("· Maestro:" in text, text)
    }

    @Test
    fun `solo hace lo marcado`() {
        val code = flow(FakeAsker(many = listOf(2), confirm = 0)).run(SetupMode.INTERACTIVE)

        assertEquals(ExitCode.ENVIRONMENT, code, "Maestro y el SDK siguen faltando")
        assertTrue(home.resolve(".android/debug.keystore").exists())
        assertFalse(home.resolve(".maestro").exists())
        assertFalse(home.resolve(".testigo/env.sh").exists())
    }
}
