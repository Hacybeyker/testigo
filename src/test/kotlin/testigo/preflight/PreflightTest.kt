package testigo.preflight

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import testigo.ExitCode
import testigo.TestigoException
import testigo.android.AndroidSdk
import testigo.artifact.Bundletool
import testigo.artifact.FakeAndroidTools
import testigo.config.AppConfig
import testigo.config.LoadedProject
import testigo.config.NetworkMode
import testigo.config.ProjectConfig
import testigo.config.RunOptions
import testigo.config.RunPlan
import testigo.config.RunPlanner
import testigo.config.SigningConfig
import testigo.maestro.FlowHeader
import testigo.maestro.FlowHeaderReader
import testigo.process.CommandResult
import testigo.process.CommandRunner
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

class PreflightTest {

    @TempDir
    lateinit var tmp: Path

    private val tools by lazy { FakeAndroidTools(tmp.resolve("sdk/adb"), tmp.resolve("jdk/bin/java")) }
    private var debuggable = true

    /** Lo que [FakeAndroidTools] no contesta: si Android ya arrancó y qué trae el artefacto. */
    private val runner = CommandRunner { command, timeout ->
        when {
            command.last().startsWith("getprop sys.boot_completed") -> CommandResult(0, "1\npackage:/system/framework/framework-res.apk\n", "")
            // Sin datos: la salud del dispositivo se prueba aparte y aquí no debe sumar avisos.
            command.last().startsWith("df -k /data") -> CommandResult(0, "", "")
            "badging" in command -> CommandResult(0, "package: name='com.empresa.app' versionCode='7' versionName='1.0'\n" + if (debuggable) "application-debuggable\n" else "", "")
            "manifest" in command -> CommandResult(0, """<manifest package="com.empresa.app" xmlns:android="x"><application android:debuggable="true"/></manifest>""", "")
            else -> tools.run(command, timeout)
        }
    }

    @BeforeEach
    fun suite() {
        tmp.resolve("suite/flows").createDirectories().resolve("entrar.yaml").writeText("")
        tmp.resolve("suite/app.apk").writeText("apk")
        tmp.resolve("suite/app.aab").writeText("aab")
    }

    private fun plan(app: AppConfig, network: NetworkMode? = null, flowApp: String? = "com.empresa.app"): RunPlan {
        val suite = tmp.resolve("suite")
        val project = LoadedProject(ProjectConfig(app = app), suite.resolve("testigo.yaml"), suite)
        return RunPlanner(suite, FlowHeaderReader { FlowHeader(appId = flowApp) }).plan(RunOptions(network = network), project)
    }

    private fun preflight(plan: RunPlan) = Preflight(
        runner = runner,
        sdk = { AndroidSdk(tools.adb, tmp.resolve("sdk/aapt2")) },
        home = tmp.resolve("home"),
        bundletool = Bundletool(runner, jar = { tmp.resolve("bundletool.jar") }, java = tools.java),
        confirm = { false },
    ).run(plan)

    @Test
    fun `si el artefacto es de otra app que la de testigo yaml, no la instala`() {
        val error = assertThrows(TestigoException::class.java) { preflight(plan(AppConfig(artifact = "app.apk", packageName = "com.empresa.otra"))) }

        assertEquals(ExitCode.ENVIRONMENT, error.exitCode)
        assertEquals("El artefacto es com.empresa.app, pero testigo.yaml dice app.package: com.empresa.otra. Corrige uno de los dos.", error.message)
        assertEquals(0, tools.count("adb", "install"))
    }

    @Test
    fun `avisa de una app que no es debuggable solo si se pidio la red de Chucker`() {
        debuggable = false

        val warnings = preflight(plan(AppConfig(artifact = "app.apk"), NetworkMode.CHUCKER)).warnings
        assertTrue(warnings.single().startsWith("com.empresa.app no es debuggable"), warnings.toString())
        assertEquals(emptyList<String>(), preflight(plan(AppConfig(artifact = "app.apk"), NetworkMode.NONE)).warnings)
    }

    @Test
    fun `avisa de un flow para otra app, y no de uno que la toma de una variable`() {
        val app = AppConfig(artifact = "app.apk")

        assertEquals(
            listOf("flows/entrar.yaml usa appId com.empresa.otra, distinto de la app que se prueba (com.empresa.app). Maestro abriría la otra: corrige el appId del flow, o el build."),
            preflight(plan(app, NetworkMode.NONE, flowApp = "com.empresa.otra")).warnings,
        )
        for (appId in listOf("com.empresa.app", "\${APP_ID}", null)) {
            assertEquals(emptyList<String>(), preflight(plan(app, NetworkMode.NONE, flowApp = appId)).warnings, "$appId")
        }
    }

    @Test
    fun `sin el keystore o su clave no firma un AAB, y dice cual falta`() {
        val app = AppConfig(artifact = "app.aab", signing = SigningConfig(keystore = "llave.jks", alias = "upload", passwordEnv = "TESTIGO_TEST_KS"))

        assertEquals("No existe el keystore de app.signing: llave.jks", assertThrows(TestigoException::class.java) { preflight(plan(app)) }.message)

        tmp.resolve("suite/llave.jks").writeText("llave")
        val missing = assertThrows(TestigoException::class.java) { preflight(plan(app)) }
        assertEquals("Falta la variable TESTIGO_TEST_KS con la clave del keystore: agrégala a .env.testigo o a tu entorno.", missing.message)
        assertEquals(0, tools.count("bundletool", "build-apks"))

        tmp.resolve("suite/.env.testigo").writeText("TESTIGO_TEST_KS=clave-super-secreta\n")
        preflight(plan(app))
        val build = tools.commands.single { it.getOrNull(3) == "build-apks" }
        assertTrue("--ks=${tmp.resolve("suite/llave.jks")}" in build && "--ks-key-alias=upload" in build, build.toString())
        assertFalse(build.any { "clave-super-secreta" in it }, build.toString())
    }
}
