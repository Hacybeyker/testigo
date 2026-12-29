package testigo.cli

import testigo.config.AppConfig
import testigo.config.LoadedProject
import testigo.config.NetworkFormat
import testigo.config.NetworkMode
import testigo.config.Profile
import testigo.config.ProjectConfig
import testigo.config.RunOptions
import testigo.config.RunPlanner
import testigo.maestro.FlowHeader
import testigo.maestro.FlowHeaderReader
import testigo.policy.LintResult
import testigo.policy.PolicyReport
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText

class EquivalentCommandTest {

    @TempDir
    lateinit var tmp: Path

    private val reader = FlowHeaderReader { FlowHeader(appId = "com.empresa.app") }

    private fun build(options: RunOptions, configFile: Path = tmp.resolve("testigo.yaml")): String {
        val project = LoadedProject(ProjectConfig(app = AppConfig(artifact = "build/app.apk")), configFile, tmp)
        val plan = RunPlanner(tmp, reader).plan(options, project)
        return EquivalentCommand.build(plan)
    }

    @Test
    fun `incluye perfil, app y flows, y omite lo que ya da el perfil`() {
        val command = build(RunOptions(profile = Profile.EVIDENCIA, record = true))

        assertEquals("testigo run --profile evidencia --app build/app.apk --flows flows", command)
    }

    @Test
    fun `incluye los flags que cambian el perfil`() {
        val command = build(
            RunOptions(
                profile = Profile.DEV,
                record = true,
                network = NetworkMode.NONE,
                tags = listOf("smoke", "perfil"),
                device = "emulator-5554",
                ci = true,
            ),
        )

        assertEquals(
            "testigo run --profile dev --app build/app.apk --flows flows --tags smoke,perfil --record --network none" +
                " --device emulator-5554 --ci",
            command,
        )
    }

    @Test
    fun `el plan dice de donde sale la calidad del video y el formato de red si no es de donde sale su fila`() {
        fun plan(options: RunOptions): String {
            val project = LoadedProject(ProjectConfig(app = AppConfig(artifact = "build/app.apk")), tmp.resolve("testigo.yaml"), tmp)
            return RunPlanRenderer.render(RunPlanner(tmp, reader).plan(options, project), dryRun = true, policy = PolicyReport(LintResult(emptyList(), emptyList()), emptyList()))
        }

        val flags = plan(RunOptions(profile = Profile.EVIDENCIA, videoBitrate = 8, networkFormat = NetworkFormat.HAR))
        assertTrue(Regex("Video +sí · 8 Mbps \\(flag\\) +\\[perfil evidencia]").containsMatchIn(flags), flags)
        assertTrue(Regex("Red +chucker · .+ \\(flag\\) +\\[perfil evidencia]").containsMatchIn(flags), flags)
        val defaults = plan(RunOptions(profile = Profile.EVIDENCIA))
        assertTrue(Regex("Video +sí · 4 Mbps +\\[perfil evidencia]").containsMatchIn(defaults), defaults)
        val chosen = plan(RunOptions(record = false, logs = true, chosen = true))
        assertTrue(Regex("Video +no +\\[elegido]").containsMatchIn(chosen), chosen)
    }

    @Test
    fun `una app en la carpeta de al lado va con una ruta que sirve en otra maquina`() {
        val command = build(RunOptions(app = Path.of("../MiApp/app.apk"), out = Path.of("../evidencia")))

        assertTrue(command.contains("--app ../MiApp/app.apk ") && command.endsWith(" --out ../evidencia"), command)
    }

    @Test
    fun `el plan dice que --env gana sobre el archivo, sin repetir la variable`() {
        tmp.resolve(".env.testigo").writeText("USER=qa\nPASSWORD=x\n")
        val project = LoadedProject(ProjectConfig(app = AppConfig(artifact = "build/app.apk")), tmp.resolve("testigo.yaml"), tmp)
        fun variables(vararg env: Pair<String, String>) = RunPlanRenderer.render(
            RunPlanner(tmp, reader).plan(RunOptions(env = mapOf(*env)), project), dryRun = true, policy = PolicyReport(LintResult(emptyList(), emptyList()), emptyList()),
        ).lines().single { it.startsWith("  Variables") }.substringAfter("Variables").trim()

        assertEquals("PASSWORD (.env.testigo) · USER, TOKEN (--env, gana sobre .env.testigo)", variables("USER" to "otro", "TOKEN" to "abc"))
        assertEquals("USER, PASSWORD (.env.testigo) · TOKEN (--env)", variables("TOKEN" to "abc"))
    }

    @Test
    fun `incluye --flow-timeout solo si vino por flag`() {
        assertFalse(build(RunOptions()).contains("--flow-timeout"))
        assertTrue(build(RunOptions(flowTimeout = 120)).endsWith("--flow-timeout 120"), build(RunOptions(flowTimeout = 120)))
    }

    @Test
    fun `incluye --repeat solo si es mas de una vez`() {
        assertFalse("--repeat" in build(RunOptions(profile = Profile.DEV, repeat = 1)))
        assertTrue(build(RunOptions(profile = Profile.DEV, repeat = 3)).endsWith(" --repeat 3"))
    }

    @Test
    fun `incluye --redact o --no-redact solo si vino por flag`() {
        assertTrue(build(RunOptions(redact = true)).endsWith(" --redact"))
        assertTrue(build(RunOptions(redact = false)).endsWith(" --no-redact"))
        assertFalse(build(RunOptions()).contains("redact"))
    }

    @Test
    fun `agrega --config si testigo yaml no esta en la carpeta actual`() {
        val command = build(RunOptions(), configFile = tmp.resolve("suite/testigo.yaml"))

        assertTrue(command.contains("--config suite/testigo.yaml"), command)
    }

    @Test
    fun `nunca incluye valores de --env`() {
        val command = build(RunOptions(env = mapOf("PASSWORD" to "secreto")))

        assertFalse(command.contains("secreto"))
        assertFalse(command.contains("--env"))
    }

    @Test
    fun `entrecomilla argumentos con espacios o comillas`() {
        assertEquals("build/app.apk", EquivalentCommand.shellQuote("build/app.apk"))
        assertEquals(listOf("'=login'", "A=b"), listOf("=login", "A=b").map(EquivalentCommand::shellQuote), "zsh expande un = inicial")
        assertEquals("'mi app/app.apk'", EquivalentCommand.shellQuote("mi app/app.apk"))
        assertEquals("'it'\\''s'", EquivalentCommand.shellQuote("it's"))
    }
}
