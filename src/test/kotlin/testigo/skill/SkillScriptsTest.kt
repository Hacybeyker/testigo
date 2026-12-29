package testigo.skill

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** `maestro-local.sh` de la skill, contra un `maestro` falso. */
@DisabledOnOs(OS.WINDOWS)
class SkillScriptsTest {

    @TempDir
    lateinit var tmp: Path

    private val scripts: Path = Path.of("skills/testigo-flows/scripts").toAbsolutePath()
    private val calls get() = tmp.resolve("llamadas.txt")

    private fun tool(name: String, body: String) {
        tmp.resolve("bin").createDirectories().resolve(name).also { it.writeText("#!/bin/sh\n$body\n") }.toFile().setExecutable(true)
    }

    private fun run(command: List<String>): Pair<Int, String> {
        val output = tmp.resolve("salida.txt")
        val builder = ProcessBuilder(command).directory(tmp.toFile()).redirectErrorStream(true).redirectOutput(output.toFile())
        builder.environment()["PATH"] = tmp.resolve("bin").toString() + ":" + System.getenv("PATH")
        val process = builder.start()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "no terminó: $command")
        return process.exitValue() to output.readText()
    }

    private fun maestro(vararg args: String): Pair<Int, String> {
        calls.deleteIfExists()
        tool("maestro", "echo \"$*\" > '$calls'")
        return run(listOf("bash", scripts.resolve("maestro-local.sh").toString()) + args)
    }

    @Test
    fun `maestro-local deja pasar solo lo que no sale de la maquina`() {
        val local = listOf(
            listOf("hierarchy", "--compact"), listOf("check-syntax", "flows/a.yaml"), listOf("--version"),
            listOf("--device", "emulator-5554", "test", "-e", "A=cloud", "flows/a.yaml"), listOf("--udid=x", "--verbose", "hierarchy"),
        )
        for (args in local) {
            val (code, out) = maestro(*args.toTypedArray())
            assertEquals(0, code, "$args: $out")
            assertEquals(args.joinToString(" "), calls.readLines().single())
        }

        val external = listOf(
            listOf("cloud", "app.apk", "flows"), listOf("record", "x.yaml"), listOf("login"), listOf("studio"), listOf("--device", "x", "cloud"),
            listOf("test", "--analyze", "x.yaml"), listOf("test", "x.yaml", "--api-key=k"), listOf("test", "--api-url", "https://x"), listOf("@argumentos"),
        )
        for (args in external) {
            val (code, out) = maestro(*args.toTypedArray())
            assertEquals(3, code, "$args: $out")
            assertFalse(calls.exists(), "$args no debe llegar a Maestro")
        }
        assertEquals(2, maestro().first)
    }
}
