package testigo.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.terminal
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.enum
import com.github.ajalt.clikt.parameters.types.path
import testigo.TestigoException
import testigo.ExitCode
import testigo.android.AndroidSdk
import testigo.artifact.Artifact
import testigo.artifact.ArtifactFormat
import testigo.artifact.ArtifactInfo
import testigo.artifact.ArtifactInspector
import testigo.artifact.Bundletool
import testigo.artifact.BuildFinder
import testigo.artifact.ChuckerDetector
import testigo.config.ConfigLoader
import testigo.config.ConfigPaths
import testigo.config.LoadedProject
import testigo.config.NetworkMode
import testigo.maestro.FlowDiscovery
import testigo.maestro.MaestroCli
import testigo.process.ProcessCommandRunner
import testigo.scaffold.Scaffold
import testigo.scaffold.ScaffoldStatus
import testigo.scaffold.SuiteAnswers
import testigo.setup.MaestroRelease
import testigo.util.displayFrom
import testigo.util.reason
import testigo.util.resolvePath
import testigo.util.resolveTyped
import java.io.IOException
import java.nio.file.FileSystemException
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

class InitCommand : CliktCommand(name = "init") {

    override fun help(context: Context): String =
        "Crea la suite en esta carpeta: testigo.yaml, flows/ con un flow de demo, .env.testigo y el .gitignore.\n\n" +
            "testigo.yaml queda con la configuración por defecto y la app que elijas (o pendiente: testigo run la pide). .env.testigo es " +
            "para los usuarios de prueba. Nunca pisa un archivo que ya existe. Después, testigo doctor."

    private val dir by option("--dir", help = "Carpeta de la suite. Por defecto, la actual; se crea si no existe.")
        .path()
    private val app by option("--app", help = "APK o AAB de la app. Sin esto, lo pregunta; sin terminal, queda pendiente.")
        .path()
    private val network by option("--network", help = "De dónde sale la red: chucker, proxy (la lee testigo, sin librería en la app) o none. Por defecto se detecta en el build.")
        .enum<NetworkMode> { it.cliName }

    override fun run() {
        val cwd = Path.of("").toAbsolutePath().normalize()
        val target = (dir?.let { cwd.resolvePath(it) } ?: cwd).toAbsolutePath().normalize()
        val info = terminal.terminalInfo
        val asker = MordantAsker.open(terminal)
        if (asker == null && info.inputInteractive && info.outputInteractive) {
            echo("! Esta terminal no deja mostrar las listas: sigo sin preguntar. Para elegir, usa --app y --network.", err = true)
        }
        val runner = ProcessCommandRunner()
        val code = InitFlow(
            dir = target,
            cwd = cwd,
            asker = asker,
            inspect = { path ->
                val format = ArtifactFormat.of(path.name) ?: return@InitFlow null
                runCatching {
                    ArtifactInspector(runner, { AndroidSdk.locate().aapt2 }, Bundletool(runner)).inspect(Artifact(path, format))
                }.getOrNull()
            },
            maestroVersion = { runCatching { MaestroCli.locate().version() }.getOrNull() },
            loadSuite = { file -> ConfigLoader.load(file, cwd) },
            out = { echo(it) },
        ).run(app?.let { cwd.resolvePath(it) }, network)
        if (code != ExitCode.OK) throw ProgramResult(code.code)
    }
}

/** El recorrido de `testigo init`, sin terminal real para poder probarlo. */
class InitFlow(
    private val dir: Path,
    private val cwd: Path,
    private val asker: Asker?,
    /** Package y versión del build; null si no se pudo leer (sin aapt2, por ejemplo). */
    private val inspect: (Path) -> ArtifactInfo?,
    private val maestroVersion: () -> String?,
    /** Un testigo.yaml que ya existe. */
    private val loadSuite: (Path) -> LoadedProject = { ConfigLoader.load(it, cwd) },
    private val chucker: (Path) -> Boolean? = { ChuckerDetector.detect(it) },
    private val builds: (Path) -> List<Path> = { BuildFinder.near(it) },
    private val out: (String) -> Unit,
) {
    private class Cancelled : RuntimeException()

    fun run(app: Path?, network: NetworkMode?): ExitCode {
        out("testigo init · crea la suite en ${dir.displayFrom(cwd).let { if (it == ".") "esta carpeta" else it }}")
        out("")
        if (app != null && (!app.isRegularFile() || ArtifactFormat.of(app.name) == null)) {
            out("Error: --app tiene que ser un .apk o un .aab que exista: ${app.displayFrom(cwd)}")
            return ExitCode.ENVIRONMENT
        }
        return try {
            create(app, network)
            ExitCode.OK
        } catch (_: Cancelled) {
            out("Cancelado: no creé nada.")
            ExitCode.CANCELLED
        } catch (e: TestigoException) {
            out("Error: ${e.message}")
            e.exitCode
        } catch (e: IOException) {
            out("Error: no pude crear la suite en ${((e as? FileSystemException)?.file?.let { Path.of(it) } ?: dir).displayFrom(cwd)}: ${e.reason()}")
            ExitCode.ENVIRONMENT
        }
    }

    private fun create(appFlag: Path?, network: NetworkMode?) {
        val config = dir.resolve(Scaffold.CONFIG)
        val existing = config.isRegularFile()
        // Con un error, se completa igual lo que falte: doctor y run dicen cuál es.
        val loaded = if (existing) runCatching { loadSuite(config) } else null
        val suite = loaded?.getOrNull()
        val configured = suite?.config?.app?.artifact
        val flows = suite?.config?.flows?.let { suite.dir.resolvePath(it) } ?: dir.resolve(Scaffold.FLOWS)
        // Un flow suelto que falta, o un testigo.yaml que no se pudo leer: el demo quedaría donde testigo run no lo busca.
        val missingFlow = flows.takeIf { it.fileName?.let(FlowDiscovery::isFlowFile) == true && !it.exists() }
        val demoFolder = flows.takeIf { missingFlow == null && loaded?.isFailure != true }
        val app = when {
            appFlag != null -> appFlag
            existing -> configured?.let { suite.dir.resolvePath(it) }?.takeIf { it.isRegularFile() }
            else -> askApp()
        }
        val info = app?.let(inspect)
        when {
            existing -> Unit
            app == null -> asker?.answered("App", "pendiente: testigo run la pide")
            info != null -> asker?.answered("App", "${ConfigPaths.relative(cwd, app)} · ${info.label}")
            else -> asker?.answered("App", "${ConfigPaths.relative(cwd, app)} · no pude leer su package (¿falta aapt2? testigo setup lo instala)")
        }
        val packageName = info?.packageName ?: if (demoFolder == null || FlowDiscovery.hasFlows(demoFolder)) null else askPackage()
        val capture = if (existing) NetworkMode.NONE else network ?: askNetwork(app)
        val answers = SuiteAnswers(
            artifact = app?.takeIf { !existing }?.let { ConfigPaths.relative(dir, it) },
            packageName = packageName,
            network = capture,
            maestroVersion = maestroVersion()?.takeIf { MaestroRelease.isVersion(it) } ?: MaestroRelease.DEFAULT_VERSION,
        )
        val results = Scaffold.write(dir, answers, demoFolder)
        if (asker != null) out("")
        results.forEach { result ->
            val name = dir.relativize(result.path).toString().replace('\\', '/').let { if (result.path.toFile().isDirectory) "$it/" else it }
            val symbol = if (result.status == ScaffoldStatus.KEPT) "–" else "✔"
            out("  $symbol $name" + result.note?.let { "   ($it)" }.orEmpty())
        }
        out("")
        out("Siguiente: testigo doctor" + if (dir != cwd) " (desde ${dir.displayFrom(cwd)})" else "")
        val ignored = if (existing) listOfNotNull("--app".takeIf { appFlag != null }, "--network".takeIf { network != null }) else emptyList()
        if (ignored.isNotEmpty()) {
            val how = listOfNotNull(
                // Desde la carpeta de la suite, que es donde se corre.
                appFlag?.let { "testigo run --app ${EquivalentCommand.shellQuote(ConfigPaths.relative(dir, it))} --save" },
                network?.let { "escribe network.capture: ${it.cliName}" },
            )
            out("  · ${ignored.joinToString(" y ")} no se ${if (ignored.size == 1) "aplicó" else "aplicaron"}: ${Scaffold.CONFIG} ya existía. Para guardarlo: ${how.joinToString(" y ")}")
        }
        if (loaded?.isFailure == true) {
            out("  · ${Scaffold.CONFIG} tiene un error: testigo doctor dice cuál. Al corregirlo, testigo init agrega el flow de demo si hace falta.")
        } else if (if (existing) configured == null else app == null) {
            out("  · Falta la app: testigo run te la pide y te ofrece guardarla en testigo.yaml, o escríbela en app.artifact.")
        }
        if (missingFlow != null) out("  · flows apunta a ${missingFlow.displayFrom(dir)}, que no existe: créalo, o pon una carpeta para que testigo init agregue uno de demo.")
        val demo = results.firstOrNull { it.path.endsWith(Scaffold.DEMO_FLOW) && it.status == ScaffoldStatus.CREATED }
        if (demo != null && packageName == null) {
            out("  · El flow de demo usa appId ${Scaffold.PLACEHOLDER_PACKAGE}: cámbialo por el package de tu app en ${demo.path.displayFrom(dir)}.")
        }
        if (demo != null) out("  · Luego, testigo run ejecuta el flow de demo: abre la app y espera a que cargue.")
    }

    /** Los builds de Gradle cercanos, una ruta escrita o nada (pendiente). Sin terminal, pendiente. */
    private fun askApp(): Path? {
        val asker = asker ?: return null
        val found = builds(dir)
        if (found.isEmpty()) {
            return typed(asker.text("Ruta del APK o AAB de la app (Enter: después, testigo run la pide)"))
        }
        val names = found.map { ConfigPaths.relative(cwd, it) }
        val width = names.maxOf { it.length } + 3
        val choices = found.mapIndexed { i, path -> Choice(names[i].padEnd(width) + BuildFinder.describe(path)) } +
            Choice("Otra ruta: la escribo") + Choice("Todavía no tengo el build: testigo run la pide")
        val index = asker.one("App que vas a probar (APK o AAB) · builds encontrados cerca de esta carpeta", choices) ?: throw Cancelled()
        return when (index) {
            in found.indices -> found[index]
            found.size -> typed(asker.text("Ruta del APK o AAB"))
            else -> null
        }
    }

    private fun typed(text: String?): Path? {
        val value = text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val path = cwd.resolveTyped(value)
        if (!path.isRegularFile() || ArtifactFormat.of(path.name) == null) {
            out("! No encontré un .apk o .aab en ${path.displayFrom(cwd)}: lo dejo pendiente.")
            return null
        }
        return path
    }

    private fun askPackage(): String? {
        val asker = asker ?: return null
        val text = asker.text("Package de la app para el flow de demo, por ejemplo com.miempresa.app (Enter: después)")?.trim()
        return text?.takeIf { it.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")) }
            ?: text?.takeIf { it.isNotEmpty() }?.let { out("! \"$it\" no parece un package: lo dejo pendiente."); null }
    }

    /** Chucker, si el build lo trae; si no, se pregunta; sin terminal, sin red. */
    private fun askNetwork(app: Path?): NetworkMode {
        val detected = app?.let(chucker)
        if (detected == true) {
            asker?.answered("Red", "con Chucker: lo encontré en el build")
            return NetworkMode.CHUCKER
        }
        val asker = asker ?: return NetworkMode.NONE
        val proxy = Choice("Con el proxy de testigo, sin librería en la app: network.capture: proxy")
        val none = Choice("Sin red: network.capture: none (se cambia después)")
        val (question, choices) = if (detected == false) {
            "El build no trae Chucker. ¿Cómo capturo la red?" to listOf(NetworkMode.PROXY to proxy, NetworkMode.NONE to none)
        } else {
            "¿Cómo capturo la red?" to listOf(NetworkMode.CHUCKER to Choice("La app trae Chucker: network.capture: chucker"), NetworkMode.PROXY to proxy, NetworkMode.NONE to none)
        }
        val index = asker.one(question, choices.map { it.second }) ?: throw Cancelled()
        return choices[index].first.also {
            asker.answered(
                "Red",
                when (it) {
                    NetworkMode.CHUCKER -> "con Chucker"
                    NetworkMode.PROXY -> "con el proxy de testigo; testigo doctor dice qué le falta al dispositivo"
                    NetworkMode.NONE -> "sin captura"
                },
            )
        }
    }
}
