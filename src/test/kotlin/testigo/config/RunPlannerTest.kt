package testigo.config

import testigo.TestigoException
import testigo.artifact.ArtifactFormat
import testigo.cli.EquivalentCommand
import testigo.maestro.FlowHeader
import testigo.maestro.FlowHeaderReader
import testigo.util.userHome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.name
import kotlin.io.path.writeText

class RunPlannerTest {

    @TempDir
    lateinit var tmp: Path

    private lateinit var suite: Path

    /** Lee los tags del nombre del archivo: "registro__smoke_onboarding.yaml" → [smoke, onboarding]. */
    private val reader = FlowHeaderReader { path ->
        val tags = path.name.substringBeforeLast('.').substringAfter("__", "").split('_').filter { it.isNotEmpty() }
        FlowHeader(appId = "com.empresa.app", tags = tags)
    }

    @BeforeEach
    fun setUp() {
        suite = tmp.resolve("suite").createDirectories()
        suite.resolve("flows/subflows").createDirectories()
        suite.resolve("flows/subflows/login.yaml").createFile()
        suite.resolve("flows/registro__smoke_onboarding.yaml").createFile()
        suite.resolve("flows/actualizar__perfil.yaml").createFile()
        suite.resolve("build").createDirectories()
        suite.resolve("build/app.aab").createFile()
    }

    private fun project(config: ProjectConfig = ProjectConfig(app = AppConfig(artifact = "build/app.aab"))) =
        LoadedProject(config, suite.resolve("testigo.yaml"), suite)

    private fun plan(options: RunOptions = RunOptions(), project: LoadedProject = project(), cwd: Path = suite) =
        RunPlanner(cwd, reader).plan(options, project)

    @Test
    fun `sin flags usa el perfil dev por defecto`() {
        val plan = plan()

        assertEquals(Resolved(Profile.DEV, Source.DEFAULT), plan.profile)
        assertEquals(Resolved(false, Source.PROFILE), plan.record)
        assertEquals(Resolved(NetworkMode.CHUCKER, Source.PROFILE), plan.network)
        assertEquals(Resolved(true, Source.PROFILE), plan.logs)
    }

    @Test
    fun `la calidad del video sale del flag, de testigo yaml o es 4 Mbps`() {
        val config = ProjectConfig(app = AppConfig(artifact = "build/app.aab"), video = VideoConfig(bitrateMbps = 6))

        assertEquals(Resolved(4, Source.DEFAULT), plan().videoBitrate)
        assertEquals(Resolved(6, Source.PROJECT), plan(project = project(config)).videoBitrate)
        assertEquals(Resolved(8, Source.FLAG), plan(RunOptions(videoBitrate = 8), project(config)).videoBitrate)
        assertThrows<TestigoException> { plan(RunOptions(videoBitrate = 12)) }
    }

    @Test
    fun `el tiempo maximo de cada flow sale del flag, de testigo yaml o es 10 minutos`() {
        val config = ProjectConfig(app = AppConfig(artifact = "build/app.aab"), defaults = DefaultsConfig(flowTimeoutS = 300))

        assertEquals(Resolved(600, Source.DEFAULT), plan().flowTimeout)
        assertEquals(Resolved(300, Source.PROJECT), plan(project = project(config)).flowTimeout)
        assertEquals(Resolved(90, Source.FLAG), plan(RunOptions(flowTimeout = 90), project(config)).flowTimeout)
        assertThrows<TestigoException> { plan(RunOptions(flowTimeout = 5)) }
        assertThrows<TestigoException> { plan(RunOptions(flowTimeout = 7200)) }
    }

    @Test
    fun `repeat es 1 por defecto y fuera de 1 a 20 es un error`() {
        assertEquals(1, plan().repeat)
        assertEquals(3, plan(RunOptions(repeat = 3)).repeat)
        val error = assertThrows<TestigoException> { plan(RunOptions(repeat = 0)) }
        assertEquals("--repeat debe estar entre 1 y 20: 0", error.message)
        assertThrows<TestigoException> { plan(RunOptions(repeat = 21)) }
    }

    @Test
    fun `el formato de la red sale del flag, de testigo yaml o es txt`() {
        val config = ProjectConfig(app = AppConfig(artifact = "build/app.aab"), network = NetworkConfig(format = NetworkFormat.HAR))

        assertEquals(Resolved(NetworkFormat.TXT, Source.DEFAULT), plan().networkFormat)
        assertEquals(Resolved(NetworkFormat.HAR, Source.PROJECT), plan(project = project(config)).networkFormat)
        assertEquals(Resolved(NetworkFormat.BOTH, Source.FLAG), plan(RunOptions(networkFormat = NetworkFormat.BOTH), project(config)).networkFormat)
    }

    @Test
    fun `defaults profile de testigo yaml elige el perfil`() {
        val config = ProjectConfig(app = AppConfig(artifact = "build/app.aab"), defaults = DefaultsConfig(Profile.EVIDENCIA))

        val plan = plan(project = project(config))

        assertEquals(Resolved(Profile.EVIDENCIA, Source.PROJECT), plan.profile)
        assertEquals(Resolved(true, Source.PROFILE), plan.record)
    }

    @Test
    fun `un flag explicito gana sobre el perfil`() {
        val plan = plan(RunOptions(profile = Profile.EVIDENCIA, record = false, logs = false, network = NetworkMode.NONE))

        assertEquals(Resolved(Profile.EVIDENCIA, Source.FLAG), plan.profile)
        assertEquals(Resolved(false, Source.FLAG), plan.record)
        assertEquals(Resolved(false, Source.FLAG), plan.logs)
        assertEquals(Resolved(NetworkMode.NONE, Source.FLAG), plan.network)
    }

    @Test
    fun `network capture none en testigo yaml desactiva la red aunque el perfil la pida`() {
        val config = ProjectConfig(app = AppConfig(artifact = "build/app.aab"), network = NetworkConfig(capture = NetworkMode.NONE))

        val plan = plan(RunOptions(profile = Profile.EVIDENCIA), project(config))

        assertEquals(Resolved(NetworkMode.NONE, Source.PROJECT), plan.network)
    }

    @Test
    fun `el perfil smoke no captura red`() {
        val plan = plan(RunOptions(profile = Profile.SMOKE))

        assertEquals(Resolved(NetworkMode.NONE, Source.PROFILE), plan.network)
    }

    @Test
    fun `las rutas de testigo yaml son relativas a su carpeta y las de los flags a la carpeta actual`() {
        val cwd = tmp

        val fromProject = plan(cwd = cwd)
        val fromFlag = plan(RunOptions(app = Path.of("suite/build/app.aab")), cwd = cwd)

        assertEquals(suite.resolve("build/app.aab"), fromProject.artifact.value.path)
        assertEquals(Source.PROJECT, fromProject.artifact.source)
        assertEquals(suite.resolve("build/app.aab"), fromFlag.artifact.value.path)
        assertEquals(Source.FLAG, fromFlag.artifact.source)
        assertEquals(ArtifactFormat.AAB, fromFlag.artifact.value.format)
    }

    @Test
    fun `sin app configurada es un error`() {
        val error = assertThrows<TestigoException> { plan(project = project(ProjectConfig())) }

        assertTrue(error.message!!.contains("--app"))
    }

    @Test
    fun `una app que no es apk ni aab es un error`() {
        assertThrows<TestigoException> { plan(RunOptions(app = Path.of("build/app.zip"))) }
    }

    @Test
    fun `una app que todavia no existe no detiene el plan`() {
        val plan = plan(RunOptions(app = Path.of("build/otra.apk")))

        assertEquals(ArtifactFormat.APK, plan.artifact.value.format)
    }

    @Test
    fun `descubre flows sin subflows y filtra por tags`() {
        val all = plan()
        val smoke = plan(RunOptions(tags = listOf("smoke")))
        val withoutSmoke = plan(RunOptions(excludeTags = listOf("smoke")))

        assertEquals(2, all.flows.size)
        assertFalse(all.flows.any { it.path.toString().contains("subflows") })
        assertEquals(listOf("registro__smoke_onboarding.yaml"), smoke.flows.map { it.path.name })
        assertEquals(2, smoke.discoveredFlows.size)
        assertEquals(listOf("actualizar__perfil.yaml"), withoutSmoke.flows.map { it.path.name })
    }

    @Test
    fun `tags sin coincidencias generan un aviso`() {
        val plan = plan(RunOptions(tags = listOf("no-existe")))

        assertTrue(plan.flows.isEmpty())
        assertTrue(plan.warnings.any { it.contains("Ningún flow") })
    }

    @Test
    fun `si ningun flow tiene el tag pedido, dice los que hay`() {
        assertEquals(
            listOf("Ningún flow tiene el tag smok. Tags de la suite: onboarding 1 · perfil 1 · smoke 1."),
            plan(RunOptions(tags = listOf("smok"))).warnings.filter { "tag" in it },
        )
        // Uno bueno y uno mal escrito: corre con el bueno, pero lo dice.
        val both = plan(RunOptions(tags = listOf("smoke", "perfl", "pago")))
        assertEquals(1, both.flows.size)
        assertTrue(both.warnings.any { it.startsWith("Ningún flow tiene los tags perfl, pago.") }, both.warnings.toString())
        assertTrue(plan(RunOptions(tags = listOf("smoke"))).warnings.none { "tag" in it })

        val untagged = RunPlanner(suite, { FlowHeader(appId = "com.empresa.app") }).plan(RunOptions(tags = listOf("smoke")), project())
        assertTrue(untagged.warnings.any { it == "Ningún flow tiene el tag smoke: ninguno de la suite tiene tags." }, untagged.warnings.toString())
    }

    @Test
    fun `avisa de un flag que no tiene efecto en esta corrida`() {
        fun effectless(options: RunOptions) = plan(options).warnings.filter { "no tiene efecto" in it }

        assertEquals(
            listOf("--video-bitrate no tiene efecto en esta corrida, que no graba video: agrega --record."),
            effectless(RunOptions(videoBitrate = 8)),
        )
        assertEquals(
            listOf("--network-format no tiene efecto en esta corrida, que no captura la red: agrega --network chucker o --network proxy."),
            effectless(RunOptions(profile = Profile.SMOKE, networkFormat = NetworkFormat.HAR)),
        )
        assertEquals(emptyList<String>(), effectless(RunOptions(profile = Profile.EVIDENCIA, videoBitrate = 8, networkFormat = NetworkFormat.HAR)))
        val config = ProjectConfig(app = AppConfig(artifact = "build/app.aab"), video = VideoConfig(bitrateMbps = 6))
        assertEquals(emptyList<String>(), plan(project = project(config)).warnings.filter { "no tiene efecto" in it }, "en testigo.yaml es para las corridas que sí graban")
    }

    @Test
    fun `sin --device usa ANDROID_SERIAL y dice que salio de ahi`() {
        fun device(options: RunOptions, vararg env: Pair<String, String>) =
            RunPlanner(suite, reader, mapOf(*env)).plan(options, project()).device

        assertEquals(Resolved("emulator-5556", Source.ANDROID_SERIAL), device(RunOptions(), "ANDROID_SERIAL" to "emulator-5556"))
        assertEquals(Resolved("abc", Source.FLAG), device(RunOptions(device = "abc"), "ANDROID_SERIAL" to "emulator-5556"))
        assertEquals(Resolved<String?>(null, Source.DEFAULT), device(RunOptions(), "ANDROID_SERIAL" to " "))
    }

    @Test
    fun `--no-keep-raw gana sobre evidence keep_raw`() {
        val config = ProjectConfig(app = AppConfig(artifact = "build/app.aab"), evidence = EvidenceConfig(keepRaw = true))

        assertEquals(Resolved(true, Source.PROJECT), plan(project = project(config)).keepRaw)
        val off = plan(RunOptions(keepRaw = false), project(config))
        assertEquals(Resolved(false, Source.FLAG), off.keepRaw)
        assertTrue(EquivalentCommand.build(off).endsWith(" --no-keep-raw"), EquivalentCommand.build(off))
    }

    @Test
    fun `lo elegido en el modo interactivo no dice que vino de un flag`() {
        val plan = plan(RunOptions(record = true, logs = false, network = NetworkMode.NONE, app = Path.of("build/app.aab"), chosen = true, videoBitrate = 8))

        assertEquals(Resolved(true, Source.CHOSEN), plan.record)
        assertEquals(Resolved(false, Source.CHOSEN), plan.logs)
        assertEquals(Resolved(NetworkMode.NONE, Source.CHOSEN), plan.network)
        assertEquals(Source.CHOSEN, plan.artifact.source)
        assertEquals(Source.FLAG, plan.videoBitrate.source, "esto sí vino de un flag")
    }

    @Test
    fun `lee env testigo por defecto y --env lo sobrescribe sin perder claves`() {
        suite.resolve(".env.testigo").writeText("# usuarios de prueba\nUSER=qa@example.com\nexport PASSWORD=\"secreto\"\n")

        val plan = plan(RunOptions(env = mapOf("USER" to "otro@example.com", "TOKEN" to "abc")))

        assertEquals(Source.DEFAULT, plan.env.fileSource)
        assertEquals(listOf("USER", "PASSWORD"), plan.env.fileKeys)
        assertEquals(listOf("USER", "TOKEN"), plan.env.inlineKeys)
        assertEquals("otro@example.com", plan.env.values["USER"])
        assertEquals("secreto", plan.env.values["PASSWORD"])
        assertFalse(plan.env.toString().contains("secreto"))
    }

    @Test
    fun `un --env-file inexistente es un error`() {
        val error = assertThrows<TestigoException> { plan(RunOptions(envFile = Path.of("no-existe.env"))) }
        assertEquals("No existe el archivo de variables: no-existe.env", error.message)
    }

    @Test
    fun `--env-file acepta un pipe, que se lee una sola vez, y no lo repite en el comando equivalente`() {
        val pipe = suite.resolve("variables")
        assertEquals(0, ProcessBuilder("mkfifo", pipe.toString()).start().waitFor())
        val writer = thread { pipe.writeText("USER=qa\nPASSWORD=secreto\n") }
        val planner = RunPlanner(suite, reader)

        val first = planner.plan(RunOptions(envFile = pipe), project())
        writer.join()
        val second = planner.plan(RunOptions(envFile = pipe), project())

        assertEquals(mapOf("USER" to "qa", "PASSWORD" to "secreto"), first.env.values)
        assertEquals(first.env.values, second.env.values, "--save vuelve a armar el plan")
        assertTrue(first.env.piped)
        assertFalse(EquivalentCommand.build(first).contains("--env-file"), EquivalentCommand.build(first))
    }

    @Test
    fun `una carpeta en --env-file es un error`() {
        val error = assertThrows<TestigoException> { plan(RunOptions(envFile = Path.of("flows"))) }
        assertEquals("--env-file espera un archivo, y flows es una carpeta.", error.message)
    }

    @Test
    fun `sin env testigo no hay variables`() {
        val plan = plan()

        assertNull(plan.env.file)
        assertTrue(plan.env.values.isEmpty())
    }

    @Test
    fun `la evidencia va a evidence junto a testigo yaml salvo que se pase --out`() {
        val byDefault = plan(cwd = tmp)
        val byFlag = plan(RunOptions(out = Path.of("salida")), cwd = tmp)

        assertEquals(Resolved(suite.resolve("evidence"), Source.DEFAULT), byDefault.out)
        assertEquals(Resolved(tmp.resolve("salida"), Source.FLAG), byFlag.out)
    }

    @Test
    fun `la sanitizacion esta apagada por defecto y sale del flag o de testigo yaml`() {
        val enabled = ProjectConfig(app = AppConfig(artifact = "build/app.aab"), redact = RedactConfig(enabled = true))

        assertEquals(Resolved(false, Source.DEFAULT), plan().redact)
        assertEquals(Resolved(true, Source.PROJECT), plan(project = project(enabled)).redact)
        assertEquals(Resolved(false, Source.FLAG), plan(RunOptions(redact = false), project(enabled)).redact)
        assertEquals(Resolved(true, Source.FLAG), plan(RunOptions(redact = true)).redact)
    }

    @Test
    fun `sin el preset base hay un aviso si se sanitiza`() {
        val withoutBase = RedactConfig(presets = listOf(RedactPreset.PII))
        val config = ProjectConfig(app = AppConfig(artifact = "build/app.aab"), redact = withoutBase)

        assertTrue(plan(RunOptions(redact = true), project(config)).warnings.any { it.contains("no incluye base") })
        assertFalse(plan(project = project(config)).warnings.any { it.contains("no incluye base") })
        assertFalse(plan(RunOptions(redact = true)).warnings.any { it.contains("no incluye base") })
    }

    @Test
    fun `avisa si una clave de redact esta escrita como una ruta`() {
        val project = project(ProjectConfig(app = AppConfig(artifact = "build/app.aab"), redact = RedactConfig(jsonKeys = listOf("user.document", "policyNumber"))))

        val warnings = plan(RunOptions(redact = true), project).warnings

        assertEquals(1, warnings.count { "redact.json_keys" in it })
        assertTrue(warnings.any { "user.document" in it && "document" in it && "policyNumber" !in it })
        assertFalse(plan(project = project).warnings.any { "redact.json_keys" in it })
    }

    @Test
    fun `keep raw genera un aviso`() {
        val plan = plan(RunOptions(keepRaw = true))

        assertEquals(Resolved(true, Source.FLAG), plan.keepRaw)
        assertTrue(plan.warnings.any { it.contains("sin sanitizar") })
    }

    @Test
    fun `una ruta con tilde es la carpeta del usuario, en testigo yaml y en los flags`() {
        val home = userHome()
        val config = ProjectConfig(app = AppConfig(artifact = "~/builds/app.apk"), evidence = EvidenceConfig(dir = "~/evidencia"))

        val fromProject = plan(project = project(config))
        assertEquals(home.resolve("builds/app.apk"), fromProject.artifact.value.path)
        assertEquals(home.resolve("evidencia"), fromProject.out.value)
        // --app=~/x: la terminal no expande el ~ que va pegado al signo igual.
        assertEquals(home.resolve("x/app.apk"), plan(RunOptions(app = Path.of("~/x/app.apk"))).artifact.value.path)
        assertEquals(suite.resolve("~raro.apk"), plan(RunOptions(app = Path.of("~raro.apk"))).artifact.value.path)
    }

    @Test
    fun `una ruta de --flows que falta es un error, y la carpeta de testigo yaml, un aviso`() {
        val error = assertThrows<TestigoException> {
            plan(RunOptions(flows = listOf(Path.of("flows"), Path.of("no-existe.yaml"), Path.of("tampoco"))))
        }
        assertTrue(error.message!!.contains("no-existe.yaml") && error.message!!.contains("tampoco"), error.message)

        val config = ProjectConfig(app = AppConfig(artifact = "build/app.aab"), flows = "casos/")
        assertTrue(plan(project = project(config)).warnings.any { "No existe la ruta de flows" in it })
    }

    @Test
    fun `sin flows pero con maestro oculta al lado, dice donde estan`() {
        val other = tmp.resolve("otra").also { it.resolve(".maestro").createDirectories() }
        other.resolve(".maestro/a.yaml").writeText("appId: com.empresa.app\n---\n- launchApp\n")
        val config = ProjectConfig(app = AppConfig(artifact = "build/app.aab"))
        val warnings = plan(project = LoadedProject(config, other.resolve("testigo.yaml"), other), cwd = other).warnings

        assertTrue(warnings.any { it == "No existe la ruta de flows: flows. Hay flows en .maestro: pon esa carpeta en flows de testigo.yaml, o en --flows" }, warnings.toString())
    }
}
