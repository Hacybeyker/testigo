package testigo.cli

import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.testing.test
import testigo.BuildInfo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** Prueba el CLI completo de punta a punta, como lo usaría un dev. */
class RunCommandTest {

    @TempDir
    lateinit var tmp: Path

    private fun cli() = TestigoCommand().subcommands(RunCommand())

    private fun suite(): Path {
        tmp.resolve("testigo.yaml").writeText(
            """
            version: 1
            app:
              artifact: build/app-qa-debug.apk
            defaults:
              profile: evidencia
            maestro:
              version: "1.0.0"
            """.trimIndent(),
        )
        tmp.resolve(".env.testigo").writeText("USER=qa@example.com\nPASSWORD=secreto\n")
        val flows = tmp.resolve("flows/perfil").createDirectories()
        flows.resolve("actualizar_datos.yaml").writeText("appId: com.empresa.app\ntags: [perfil, smoke]\n---\n- launchApp\n")
        return tmp.resolve("testigo.yaml")
    }

    @Test
    fun `dry-run imprime el plan y el comando equivalente`() {
        val config = suite()

        val result = cli().test("run --dry-run --config $config --tags smoke")

        assertEquals(0, result.statusCode, result.output)
        assertTrue(result.stdout.contains("simulación (--dry-run)"), result.stdout)
        assertTrue(result.stdout.contains("evidencia"), result.stdout)
        assertTrue(result.stdout.contains("actualizar_datos.yaml"), result.stdout)
        assertTrue(result.stdout.contains("USER, PASSWORD"), result.stdout)
        assertTrue(result.stdout.contains("Comando equivalente"), result.stdout)
        assertTrue(result.stdout.contains("Local-only") && result.stdout.contains("sin violaciones"), result.stdout)
        assertFalse(result.output.contains("secreto"), "nunca se imprimen valores de variables")
    }

    @Test
    fun `un flow con assertWithAI termina con codigo 3 sin ejecutar Maestro`() {
        val config = suite()
        tmp.resolve("flows/perfil/con_ia.yaml").writeText(
            "appId: com.empresa.app\ntags: [perfil]\n---\n- launchApp\n- assertWithAI:\n    assertion: \"Se ve la pantalla de inicio\"\n",
        )

        val result = cli().test("run --config $config")

        assertEquals(3, result.statusCode, result.output)
        assertTrue(result.stdout.contains("con_ia.yaml:5"), result.stdout)
        assertTrue(result.stderr.contains("política local-only"), result.stderr)
    }

    @Test
    fun `un subflow sin configuracion termina con codigo 2 tambien en --dry-run y dice que agregar`() {
        val config = suite()
        tmp.resolve("flows/subflows").createDirectories().resolve("login.yaml").writeText("- tapOn: \"Entrar\"\n")
        tmp.resolve("flows/perfil/actualizar_datos.yaml")
            .writeText("appId: com.empresa.app\ntags: [perfil, smoke]\n---\n- launchApp\n- runFlow: ../subflows/login.yaml\n")

        val result = cli().test("run --dry-run --config $config")

        assertEquals(2, result.statusCode, result.output)
        assertTrue(result.stdout.contains("Formato de Maestro: 1 archivo que no acepta"), result.stdout)
        assertTrue(result.stdout.contains("flows/subflows/login.yaml  no empieza con la configuración"), result.stdout)
        assertTrue(result.stdout.contains("    Agrega al inicio:\n      appId: com.empresa.app\n      ---"), result.stdout)
        assertTrue(result.stderr.contains("Maestro no aceptaría un archivo de flows"), result.stderr)
    }

    @Test
    fun `sin --dry-run el preflight termina con codigo 2 si la app no existe`() {
        val config = suite()

        val result = cli().test("run --config $config")

        assertEquals(2, result.statusCode, result.output)
        assertTrue(result.stderr.contains("La app no existe"), result.stderr)
    }

    @Test
    fun `--dry-run termina diciendo que impide la corrida, sin cambiar el codigo de salida`() {
        val config = suite()

        val missing = cli().test("run --dry-run --config $config --tags no-existe")
        assertEquals(0, missing.statusCode, missing.output)
        val reasons = missing.stdout.substringAfter("Así no correría\n").lines()
        assertTrue(reasons[0].startsWith("  ✖ La app no existe: ") && "build/app-qa-debug.apk" in reasons[0], missing.stdout)
        assertEquals("  ✖ No hay flows que ejecutar: revisa --flows, --tags y --exclude-tags.", reasons[1])

        tmp.resolve("build").createDirectories().resolve("app-qa-debug.apk").writeText("x")
        val ready = cli().test("run --dry-run --config $config")
        assertFalse(ready.stdout.contains("Así no correría"), ready.stdout)
    }

    @Test
    fun `si no se puede escribir la evidencia lo dice antes de tocar el dispositivo`() {
        val config = suite()
        tmp.resolve("build").createDirectories().resolve("app-qa-debug.apk").writeText("x")
        val file = tmp.resolve("ocupado").also { it.writeText("un archivo") }

        val result = cli().test("run --config $config --out $file/evidencia")
        assertEquals(2, result.statusCode, result.output)
        assertTrue(result.stderr.contains("no es una carpeta") && result.stderr.contains("--out o evidence.dir"), result.stderr)
        assertFalse(result.stdout.contains("Preflight"), result.stdout)
        assertTrue(cli().test("run --dry-run --config $config --out $file/evidencia").stdout.contains("Así no correría"))

        val locked = tmp.resolve("cerrada").createDirectories()
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("r-xr-xr-x"))
        // Quien corre como root puede escribir igual.
        assumeFalse(Files.isWritable(locked))
        val denied = cli().test("run --config $config --out $locked/evidencia")
        assertEquals(2, denied.statusCode, denied.output)
        assertTrue(denied.stderr.contains("No tienes permiso para escribir en"), denied.stderr)
    }

    @Test
    fun `list avisa de un --tags vacio y de un tag que nadie tiene, y sin suite dice como seguir`() {
        val config = suite()
        fun list(vararg args: String) = TestigoCommand().subcommands(ListCommand()).test(listOf("list", *args))

        val empty = list("--config", "$config", "--tags", "")
        assertEquals(0, empty.statusCode, empty.output)
        assertTrue(empty.stderr.contains("--tags está vacío: no filtra"), empty.output)
        val typo = list("--config", "$config", "--tags", "smok")
        assertEquals(0, typo.statusCode, typo.output)
        assertTrue(typo.stderr.contains("Ningún flow tiene el tag smok. Tags de la suite: perfil 1 · smoke 1."), typo.output)
    }

    @Test
    fun `un error de configuracion termina con codigo 2 y sin stacktrace`() {
        tmp.resolve("testigo.yaml").writeText("version: 1\n")

        val result = cli().test("run --dry-run --config ${tmp.resolve("testigo.yaml")}")

        assertEquals(2, result.statusCode)
        assertTrue(result.stderr.startsWith("Error: Falta la app"), result.stderr)
    }

    @Test
    fun `--save guarda los flags en testigo yaml y conserva el resto, pero no con --dry-run`() {
        val config = suite()
        val before = config.readText()

        val dry = cli().test("run --dry-run --save --config $config --profile smoke")
        assertEquals(0, dry.statusCode, dry.output)
        assertTrue(dry.stdout.contains("--dry-run: no guardé nada"), dry.stdout)
        assertEquals(before, config.readText())

        // Sin --dry-run guarda antes del preflight, que aquí termina con 2 porque la app no existe.
        val result = cli().test("run --save --config $config --profile smoke --video-bitrate 6")

        assertEquals(2, result.statusCode, result.output)
        assertTrue(result.stdout.contains("✔ Guardado en testigo.yaml: defaults.profile, video.bitrate_mbps"), result.stdout)
        assertEquals(
            before.replace("profile: evidencia", "profile: smoke") + "\n\nvideo:\n  bitrate_mbps: 6\n",
            config.readText(),
        )
    }

    @Test
    fun `--save no guarda nada si la corrida no puede empezar, y dice que`() {
        val config = suite()
        val before = config.readText()
        tmp.resolve("flows/perfil/con_ia.yaml").writeText("appId: com.empresa.app\n---\n- assertWithAI:\n    assertion: \"x\"\n")

        val blocked = cli().test("run --save --config $config --profile smoke")

        assertEquals(3, blocked.statusCode, blocked.output)
        assertEquals(before, config.readText())
        assertTrue(blocked.stdout.contains("no guardé nada en testigo.yaml"), blocked.stdout)

        tmp.resolve("flows/perfil/con_ia.yaml").writeText("appId: com.empresa.app\n---\n- launchApp\n")
        val noFlows = cli().test("run --save --config $config --profile smoke --tags no-existe")
        assertEquals(2, noFlows.statusCode, noFlows.output)
        assertEquals(before, config.readText())
    }

    @Test
    fun `--save dice que no guardo y por que, en vez de que ya tiene esos valores`() {
        val config = suite()
        val before = config.readText()

        val missing = cli().test("run --save --config $config --app ${tmp.resolve("no-existe.apk")}")
        assertTrue(missing.stderr.contains("--save no guardó --app: no existe"), missing.output)
        assertFalse(missing.stdout.contains("ya tiene esos valores"), missing.stdout)

        val two = tmp.resolve("flows/perfil/actualizar_datos.yaml")
        val several = cli().test("run --save --config $config --flows $two --flows ${tmp.resolve("flows")}")
        assertTrue(several.stderr.contains("--save no guardó --flows: testigo.yaml guarda una sola ruta"), several.output)

        val byHand = cli().test("run --save --config $config --network none --flow-timeout 77 --keep-raw")
        listOf("--network: escríbelo en network.capture", "--flow-timeout: escríbelo en defaults.flow_timeout_s", "--keep-raw: escríbelo en evidence.keep_raw").forEach {
            assertTrue(byHand.stderr.contains("--save no guardó $it"), byHand.output)
        }

        val nothing = cli().test("run --save --config $config --record")
        assertTrue(nothing.stderr.contains("--save: no hay nada que guardar"), nothing.output)

        val same = cli().test("run --save --config $config --profile evidencia")
        assertTrue(same.stdout.contains("ya tiene esos valores"), same.output)
        assertEquals(before, config.readText())
    }

    /** Acepta lo que ya viene marcado; [save] es la respuesta a guardar en testigo.yaml. */
    private class AcceptAll(private val save: Int = 0) : Asker {
        val asked = mutableListOf<String>()
        val offered = mutableListOf<List<Choice>>()

        override fun one(title: String, choices: List<Choice>, cursor: Int): Int = save.also { asked += title }

        override fun many(title: String, choices: List<Choice>): List<Int> {
            asked += title
            offered += choices
            return choices.indices.filter { choices[it].selected }
        }

        override fun text(title: String): String = "build/app-qa-debug.apk".also { asked += title }

        override fun answered(label: String, value: String) = Unit
    }

    private fun interactive(asker: Asker?, args: String) =
        TestigoCommand().subcommands(RunCommand { asker }).test(args, inputInteractive = true, outputInteractive = true)

    @Test
    fun `en una terminal, --dry-run no pregunta si guarda ni cambia testigo yaml`() {
        val config = suite()
        val before = config.readText()
        val asker = AcceptAll()

        val result = interactive(asker, "run --dry-run --config $config --no-record")

        assertEquals(0, result.statusCode, result.output)
        assertFalse(asker.asked.any { it.startsWith("¿Guardo") }, asker.asked.toString())
        assertEquals(before, config.readText())
    }

    @Test
    fun `si la terminal no puede mostrar las listas, corre con testigo yaml y dice que flags usar`() {
        val config = suite()

        val result = interactive(asker = null, "run --dry-run --config $config")

        assertEquals(0, result.statusCode, result.output)
        assertTrue(result.stderr.contains("! Esta terminal no deja mostrar las listas"), result.stderr)
        assertTrue(result.stderr.contains("--profile, --flows y --app"), result.stderr)
        assertTrue(result.stdout.contains("Comando equivalente"), result.stdout)
    }

    @Test
    fun `en una terminal, --save tambien guarda los demas flags y el plan los muestra de testigo yaml`() {
        val config = suite()

        val result = interactive(AcceptAll(), "run --save --config $config --no-record --video-bitrate 6 --redact")

        assertEquals(2, result.statusCode, result.output)
        assertTrue(result.stdout.contains("✔ Guardado en testigo.yaml: defaults.profile, video.bitrate_mbps, redact.enabled"), result.output)
        assertTrue(config.readText().contains("profile: dev"), config.readText())
        assertTrue(config.readText().contains("bitrate_mbps: 6"), config.readText())
    }

    @Test
    fun `una ruta de --flows que no existe termina con codigo 2 aunque las demas existan`() {
        val config = suite()

        val result = cli().test("run --dry-run --config $config --flows ${tmp.resolve("flows")} --flows ${tmp.resolve("no-existe.yaml")}")

        assertEquals(2, result.statusCode, result.output)
        assertTrue(result.stderr.contains("No existe la ruta de --flows"), result.stderr)
        assertTrue(result.stderr.contains("no-existe.yaml"), result.stderr)
    }

    @Test
    fun `--tags y --exclude-tags se pueden repetir, y --env exige el signo igual`() {
        val config = suite()
        tmp.resolve("flows/otro.yaml").writeText("appId: com.empresa.app\ntags: [pagos]\n---\n- launchApp\n")
        tmp.resolve("flows/tercero.yaml").writeText("appId: com.empresa.app\ntags: [login]\n---\n- launchApp\n")

        val two = cli().test("run --dry-run --config $config --tags smoke --tags pagos,login")
        assertTrue(two.stdout.contains("Flows: 3 de 3 (tags: smoke, pagos, login)"), two.output)
        val excluded = cli().test("run --dry-run --config $config --exclude-tags smoke --exclude-tags pagos")
        assertTrue(excluded.stdout.contains("Flows: 1 de 3"), excluded.output)
        val empty = cli().test(listOf("run", "--dry-run", "--config", config.toString(), "--tags", ""))
        assertTrue(empty.stdout.contains("--tags está vacío: no filtra"), empty.output)

        val env = cli().test("run --dry-run --config $config --env CLAVE_SECRETA")
        assertEquals(2, exitCodeOf(env.statusCode), env.output)
        assertTrue(env.output.contains("--env: espera KEY=VALOR"), env.output)
        assertFalse(env.output.contains("CLAVE_SECRETA"), "puede ser un valor: no se repite")
        assertEquals(0, cli().test("run --dry-run --config $config --env VACIA= --env URL=a=b").statusCode)
    }

    /** `main` pasa a 2 el 1 de un error de uso de Clikt. */
    private fun exitCodeOf(status: Int) = if (status == 1) 2 else status

    @Test
    fun `--version muestra la version`() {
        val result = cli().test("--version")

        assertTrue(result.stdout.contains(BuildInfo.VERSION), result.stdout)
    }
}
