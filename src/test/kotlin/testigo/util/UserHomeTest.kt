package testigo.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import testigo.maestro.MaestroCli
import testigo.preflight.TestigoHome
import testigo.process.CommandResult
import testigo.setup.Machine
import java.nio.file.Path

@DisabledOnOs(OS.WINDOWS)
class UserHomeTest {

    private val java = Path.of(System.getProperty("user.home"))

    @Test
    fun `la carpeta personal es HOME, como en install sh, y sin una que sirva la de Java`() {
        assertEquals(Path.of("/github/home"), userHome(mapOf("HOME" to "/github/home")))
        listOf(emptyMap(), mapOf("HOME" to ""), mapOf("HOME" to "relativa")).forEach { assertEquals(java, userHome(it), "$it") }
    }

    @Test
    fun `setup, la busqueda de Maestro y la carpeta de estado usan la misma`() {
        val env = mapOf("HOME" to "/github/home", "PATH" to "")

        assertEquals(Path.of("/github/home/.testigo"), TestigoHome.dir(env))
        val state = Machine.inspect(env = env, osName = "Linux", arch = "amd64", appHome = null, maestroVersion = { null }, tools = { _, _ -> CommandResult(0, "", "") })
        assertEquals(Path.of("/github/home"), state.home)
        assertEquals(Path.of("/github/home/.testigo/env.sh"), state.shell.envFile)
        assertEquals(Path.of("/github/home/Android/Sdk"), state.sdkRoot)
        assertEquals("/github/home/x", "~/x".expandHome(userHome(env).toString()))
        val _ = runCatching { MaestroCli.locate(env) }.onSuccess { error("no hay un Maestro en /github/home") }
    }
}
