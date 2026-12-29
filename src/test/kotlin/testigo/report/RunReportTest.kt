package testigo.report

import testigo.cli.RunResultRenderer
import testigo.ExitCode
import testigo.android.DeviceInfo
import testigo.artifact.Artifact
import testigo.artifact.ArtifactFormat
import testigo.artifact.ArtifactInfo
import testigo.maestro.FlowFile
import testigo.maestro.FlowHeader
import testigo.maestro.FlowResult
import testigo.maestro.FlowStatus
import testigo.maestro.RunResult
import testigo.network.NetworkOutcome
import testigo.network.NetworkSummary
import testigo.redact.Leak
import testigo.redact.RedactRules
import testigo.redact.Redactor
import testigo.util.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class RunReportTest {

    @TempDir
    lateinit var tmp: Path

    private fun network(vararg alerts: NetworkSummary.Alert, requests: Int = 8) = NetworkOutcome(
        summary = NetworkSummary(requests, alerts.count { it.error }, alerts.count { it.slow }, 3_000, emptyList(), emptyList(), alerts.toList()),
    )

    private fun flow(name: String, status: FlowStatus, network: NetworkOutcome? = null, reason: String? = null, crash: String? = null) =
        FlowResult(
            name = name,
            flow = FlowFile(tmp.resolve("flows/$name.yaml"), FlowHeader(appId = "com.empresa.app")),
            dir = tmp.resolve("evidence/run/$name"),
            status = status,
            duration = 52.seconds,
            report = null,
            reason = reason,
            crash = crash,
            network = network,
        )

    private val serverError = NetworkSummary.Alert("PUT", "api.qa.example.com", "/profile", 500, 640, error = true, slow = false)

    private fun result(sanitized: Boolean = false) = RunResult(
        dir = tmp.resolve("evidence/20261016-213000_PROJ-123_a1b2c3d").createDirectories(),
        flows = listOf(
            flow("registro", FlowStatus.PASSED, network(requests = 11)),
            flow("actualizar_datos", FlowStatus.FAILED, network(serverError), reason = "[Failed] actualizar_datos (5s) (Element not found: Guardado)"),
            flow("login", FlowStatus.FAILED, reason = "crash de la app: java.lang.IllegalStateException: boom", crash = "java.lang.IllegalStateException: boom"),
        ),
        duration = 2_500.milliseconds + 120.seconds,
        sanitized = sanitized,
        startedAt = ZonedDateTime.of(2026, 10, 16, 21, 30, 0, 0, ZoneOffset.ofHours(-5)),
    )

    private fun context(ci: Boolean = false) = RunContext(
        profile = "evidencia",
        device = DeviceInfo("NJ4", "21091116AG", "13", 33),
        app = ArtifactInfo(Artifact(tmp.resolve("app-qa.aab"), ArtifactFormat.AAB), "com.empresa.app", 340, "3.4.0", true, "ab".repeat(32)),
        maestroVersion = "2.11.0",
        git = GitInfo("app", "feature/PROJ-123-perfil", "a1b2c3d", dirty = false, ticket = "PROJ-123"),
        options = mapOf("profile" to "evidencia", "redact" to false, "env_keys" to listOf("PASSWORD")),
        ci = ci,
    )

    @Test
    fun `una corrida interrumpida lo dice en el summary y en metadata, y sale con codigo 2`() {
        val base = result()
        val interrupted = base.copy(
            flows = listOf(flow("registro", FlowStatus.PASSED).copy(deviceNote = "el dispositivo se reinició antes de este flow")),
            aborted = "emulator-5554 no estuvo listo en 3m: Android todavía está arrancando.",
            notRun = 2,
        )

        val summary = RunReport.summary(interrupted, context(), tmp)
        assertTrue(" · interrumpida · 1 de 1 pasaron · 2 sin correr · " in summary.lines()[1] + " · ", "el resumen no dice que pasaron todos: ${summary.lines()[1]}")
        assertFalse("todos pasaron" in summary || "· pasó ·" in summary, summary)
        assertTrue("**Corrida interrumpida:** emulator-5554 no estuvo listo en 3m" in summary, summary)
        assertTrue("No corrieron 2 corridas." in summary, summary)
        assertTrue("### Dispositivo\n- **registro**: el dispositivo se reinició antes de este flow" in summary, summary)
        assertEquals(ExitCode.ENVIRONMENT, interrupted.exitCode)

        val metadata = Json.parse(Json.write(RunReport.metadata(interrupted, context(), tmp))) as Map<*, *>
        assertEquals(2L, metadata["not_run"])
        assertTrue((metadata["aborted"] as String).contains("no estuvo listo"))
        assertEquals(2L, metadata["exit_code"])
        val flow = (metadata["flows"] as List<*>).single() as Map<*, *>
        assertEquals(false, flow["timed_out"])
        assertEquals("el dispositivo se reinició antes de este flow", flow["device_note"])
    }

    @Test
    fun `una corrida interrumpida cuenta los flows que corrieron y los que no, tambien con fallos o sin ninguno`() {
        fun header(result: RunResult) = RunReport.summary(result, context(), tmp).lines()[1]
        val base = result()
        val reason = "emulator-5554 no estuvo listo en 3m: Android todavía está arrancando."

        val someFailed = base.copy(
            flows = listOf(flow("registro", FlowStatus.PASSED), flow("login", FlowStatus.FAILED, reason = "[Failed] login (5s) (Element not found: Hola)")),
            aborted = reason,
            notRun = 1,
        )
        assertTrue(" · interrumpida · 1 de 2 pasaron · 1 sin correr · " in header(someFailed) + " · ", header(someFailed))

        val noneRan = base.copy(flows = emptyList(), aborted = reason, notRun = 4)
        val none = header(noneRan)
        assertTrue(" · interrumpida · 4 sin correr · " in none + " · ", none)
        assertFalse("0 flows" in none || "todos pasaron" in none, "sin flows corridos no hay nada que haya pasado: $none")
    }

    @Test
    fun `una corrida completa no trae aborted en metadata`() {
        val metadata = Json.parse(Json.write(RunReport.metadata(result(), context(), tmp))) as Map<*, *>

        assertFalse(metadata.containsKey("aborted"))
        assertFalse(RunReport.summary(result(), context(), tmp).contains("Corrida interrumpida"))
    }

    @Test
    fun `con repeat el summary dice cuantas veces paso cada flow y cuales son intermitentes`() {
        val base = result()
        fun run(name: String, attempt: Int, status: FlowStatus, reason: String? = null) =
            flow(name, status, reason = reason).copy(attempt = attempt, dir = base.dir.resolve("$name/$attempt"))
        val result = base.copy(
            flows = listOf(
                run("registro", 1, FlowStatus.PASSED),
                run("login", 1, FlowStatus.FAILED, "[Failed] login (5s) (Element not found: Hola)"),
                run("registro", 2, FlowStatus.PASSED),
                run("login", 2, FlowStatus.PASSED),
            ),
            repeat = 2,
        )

        val summary = RunReport.summary(result, context(), tmp)
        assertTrue("· 2 flows × 2 · 3 de 4 pasaron · 1 intermitente ·" in summary, summary)
        assertTrue("| registro | ✅ ✅ | 2/2 estable | 52.0 s | — |" in summary, summary)
        assertTrue("| login | ❌ ✅ | 1/2 intermitente | 52.0 s | — |" in summary, summary)
        assertTrue("- **login (ronda 1)**: [Failed] login (5s) (Element not found: Hola)" in summary, summary)

        val metadata = RunReport.metadata(result, context(), tmp)
        assertEquals(2, metadata["repeat"])
        assertEquals(listOf("login"), metadata["flaky"])
        @Suppress("UNCHECKED_CAST")
        val flows = metadata["flows"] as List<Map<String, Any?>>
        assertEquals(listOf(1, 1, 2, 2), flows.map { it["attempt"] })
        assertEquals("login/1", flows[1]["dir"])
        assertEquals(ExitCode.FLOW_FAILED.code, metadata["exit_code"])
        assertTrue("<testcase name=\"login #1\"" in RunReport.junit(result), RunReport.junit(result))
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `USO md documenta los mismos campos que se escriben en metadata`() {
        val base = result()
        // Con todo lo que solo aparece a veces: rondas, una corrida cortada, alertas y leaks.
        val full = base.copy(
            flows = listOf(flow("login", FlowStatus.FAILED, network(serverError), reason = "x").copy(leaks = listOf(Leak(Path.of("logcat.txt"), 3, "jwt")))),
            repeat = 2, aborted = "adb no contesta", notRun = 1,
        )

        val metadata = RunReport.metadata(full, context(), tmp)

        assertEquals(MetadataDocs.top, metadata.keys)
        listOf("git", "app", "device", "tools").forEach { assertEquals(MetadataDocs.of(it), (metadata[it] as Map<String, Any?>).keys, it) }
        val flow = (metadata["flows"] as List<Map<String, Any?>>).single()
        assertEquals(MetadataDocs.flow, flow.keys)
        val network = flow["network"] as Map<String, Any?>
        assertEquals(MetadataDocs.network, network.keys)
        assertEquals(MetadataDocs.alert, (network["alerts"] as List<Map<String, Any?>>).single().keys)
        assertEquals(MetadataDocs.leak, (flow["leaks"] as List<Map<String, Any?>>).single().keys)
    }

    @Test
    fun `sin repeat no hay campos de rondas en metadata`() {
        val metadata = RunReport.metadata(result(), context(), tmp)
        assertFalse("repeat" in metadata)
        @Suppress("UNCHECKED_CAST")
        val flows = metadata["flows"] as List<Map<String, Any?>>
        assertFalse("attempt" in flows.first())
    }

    @Test
    fun `el summary y la consola muestran el name del flow, y metadata y junit siguen con el de la carpeta`() {
        val base = result()
        val result = base.copy(flows = listOf(flow("Iniciar_sesion", FlowStatus.FAILED, network(serverError), reason = "x").copy(title = "Iniciar sesión")))

        val summary = RunReport.summary(result, context(), tmp)
        assertTrue("| Iniciar sesión | ❌ |" in summary && "- **Iniciar sesión**: x" in summary && "### Alertas de red · Iniciar sesión" in summary, summary)
        assertFalse("Iniciar_sesion" in summary, summary)
        assertTrue("✗ Iniciar sesión  " in RunResultRenderer.render(result, tmp), RunResultRenderer.render(result, tmp))
        val twice = result.copy(repeat = 2)
        assertTrue("| Iniciar sesión | ❌ |" in RunReport.summary(twice, context(), tmp) && "✗ Iniciar sesión  " in RunResultRenderer.render(twice, tmp))

        @Suppress("UNCHECKED_CAST")
        assertEquals("Iniciar_sesion", (RunReport.metadata(result, context(), tmp)["flows"] as List<Map<String, Any?>>).single()["name"])
        assertTrue("<testcase name=\"Iniciar_sesion\"" in RunReport.junit(result) && "<testcase name=\"Iniciar_sesion #1\"" in RunReport.junit(twice))
    }

    @Test
    fun `un 500 del backend aparece en las alertas del summary`() {
        val summary = RunReport.summary(result(), context(), tmp)

        assertTrue(summary.startsWith("## E2E · PROJ-123 · a1b2c3d · com.empresa.app 3.4.0 (340) · AAB\n"), summary)
        assertTrue(summary.contains("21091116AG · Android 13 (API 33) · perfil evidencia · 3 flows · 2 fallaron · 2 min 2 s"), summary)
        assertTrue(summary.contains("| actualizar_datos | ❌ | 52.0 s | 8 | PUT /profile → 500 |"), summary)
        assertTrue(summary.contains("| login | ❌ | 52.0 s | — | crash: IllegalStateException |"), summary)
        val anr = result().copy(flows = listOf(flow("login", FlowStatus.FAILED).copy(anr = "Input dispatching timed out")))
        assertTrue(RunReport.summary(anr, context(), tmp).contains("| login | ❌ | 52.0 s | — | ANR |"))
        assertTrue(Json.write(RunReport.metadata(anr, context(), tmp)).contains("\"anr\": \"Input dispatching timed out\""))
        assertTrue(summary.contains("| registro | ✅ | 52.0 s | 11 | — |"), summary)
        assertTrue(
            summary.contains(
                "### Alertas de red · actualizar_datos\n| Método | Endpoint | Status | Veces | Tiempo máx |\n" +
                    "| --- | --- | --- | --- | --- |\n| PUT | /profile | 500 | 1 | 640 ms |",
            ),
            summary,
        )
        assertTrue(summary.contains("- **actualizar_datos**: [Failed] actualizar_datos (5s) (Element not found: Guardado)"), summary)
        assertTrue(summary.contains("Evidencia sin sanitizar"), summary)
    }

    @Test
    fun `las alertas iguales se agrupan con su cantidad`() {
        fun offline(path: String) = NetworkSummary.Alert("GET", "api.themoviedb.org", path, null, null, error = true, slow = false, errorType = "UnknownHostException")
        val alerts = arrayOf(offline("/3/discover/movie"), offline("/3/discover/movie"), offline("/3/movie/upcoming"), offline("/3/discover/movie"))
        val run = result().copy(flows = listOf(flow("sin_red", FlowStatus.PASSED, network(*alerts))))

        val summary = RunReport.summary(run, context(), tmp)

        assertTrue(
            summary.contains(
                "| sin_red | ✅ | 52.0 s | 8 | GET /3/discover/movie → sin respuesta (UnknownHostException) ×3, " +
                    "GET /3/movie/upcoming → sin respuesta (UnknownHostException) |",
            ),
            summary,
        )
        assertTrue(summary.contains("| GET | /3/discover/movie | sin respuesta (UnknownHostException) | 3 | — |"), summary)
        assertEquals(
            listOf(
                "GET sin respuesta (UnknownHostException) · api.themoviedb.org/3/discover/movie ×3",
                "GET sin respuesta (UnknownHostException) · api.themoviedb.org/3/movie/upcoming",
            ),
            run.flows.single().network!!.summary!!.alertLines(),
        )
    }

    @Test
    fun `el summary dice que evidencia falta, por que y en que flows`() {
        val noNetwork = NetworkOutcome(note = "run-as falló en com.empresa.app")
        val run = result().copy(
            flows = listOf(
                flow("uno", FlowStatus.PASSED, noNetwork),
                flow("dos", FlowStatus.PASSED, noNetwork).copy(videoNote = "no se pudo traer el video del dispositivo"),
            ),
        )

        val summary = RunReport.summary(run, context(), tmp)

        assertTrue("### Evidencia que falta\n- **Red** (en todos): run-as falló en com.empresa.app\n- **Video** (dos): no se pudo traer" in summary, summary)
        assertFalse("Evidencia que falta" in RunReport.summary(result(), context(), tmp))

        // En una segunda ronda, sin que `#2` quede como un enlace a otro issue ni como código.
        val rounds = run.copy(repeat = 2, flows = listOf(flow("entrar", FlowStatus.PASSED), flow("entrar", FlowStatus.PASSED).copy(attempt = 2, logsNote = "sin logcat")))
        assertTrue("- **Logs** (entrar (ronda 2)): sin logcat" in RunReport.summary(rounds, context(), tmp))
    }

    @Test
    fun `lo que falta y los datos posibles del flow que quedo a medias tambien se dicen`() {
        val base = result(sanitized = true)
        val cut = flow("pagar", FlowStatus.FAILED).copy(dir = base.dir.resolve("pagar"), possibleLeaks = listOf(Leak(Path.of("logcat.txt"), 4, "posible clave password")), videoNote = "sin video")
        val run = base.copy(flows = listOf(flow("login", FlowStatus.PASSED)), aborted = "se cortó antes de terminar (Ctrl+C)", interrupted = cut, cancelled = true)

        val summary = RunReport.summary(run, context(), tmp)

        assertTrue("sin hallazgos seguros" in summary && "`pagar/logcat.txt:4`" in summary, summary)
        assertTrue("- **Video** (pagar): sin video" in summary, summary)
        assertTrue("! 1 dato posible sin enmascarar" in RunResultRenderer.render(run, tmp))
    }

    @Test
    fun `si no entran todas las alertas nombra el archivo que si se escribio`() {
        val alerts = Array(30) { NetworkSummary.Alert("GET", "api.qa.example.com", "/v1/recurso$it", 500, 90, error = true, slow = false) }
        fun summary(outcome: NetworkOutcome): String {
            val run = result().copy(flows = listOf(flow("muchas", FlowStatus.PASSED, outcome)))
            return RunReport.summary(run, context(), tmp)
        }

        val dir = tmp.resolve("evidence/run/muchas")
        assertTrue("más en `../run/muchas/network.har`" in summary(network(*alerts).copy(har = dir.resolve("network.har"))))
        assertTrue("más en `../run/muchas/network.txt`" in summary(network(*alerts).copy(text = dir.resolve("network.txt"), har = dir.resolve("network.har"))))
    }

    @Test
    fun `metadata trae app, dispositivo, git, flows con alertas y estado de la evidencia`() {
        val metadata = Json.parse(Json.write(RunReport.metadata(result(sanitized = true), context(), tmp))) as Map<*, *>

        assertEquals("20261016-213000_PROJ-123_a1b2c3d", metadata["run_id"])
        assertEquals("2026-10-16T21:30:00-05:00", metadata["started_at"])
        assertEquals(122.5, metadata["duration_s"])
        assertEquals("PROJ-123", (metadata["git"] as Map<*, *>)["ticket"])
        assertEquals(340L, (metadata["app"] as Map<*, *>)["version_code"])
        assertEquals(33L, (metadata["device"] as Map<*, *>)["sdk"])
        val flows = metadata["flows"] as List<*>
        val alert = (((flows[1] as Map<*, *>)["network"] as Map<*, *>)["alerts"] as List<*>).single() as Map<*, *>
        assertEquals(500L, alert["status"])
        assertEquals("failed", (flows[2] as Map<*, *>)["status"])
        assertEquals(1L, metadata["passed"])
        assertEquals(ExitCode.FLOW_FAILED.code.toLong(), metadata["exit_code"])
        assertEquals("OK", metadata["evidence_status"])
        assertEquals(listOf("PASSWORD"), (metadata["options"] as Map<*, *>)["env_keys"])
    }

    @Test
    fun `escribe summary y metadata en la carpeta de la corrida, y junit solo con --ci`() {
        val withoutCi = RunReport.write(result(), context(), tmp, Redactor.NONE)
        assertTrue(withoutCi.summary.exists() && withoutCi.metadata.exists())
        assertNull(withoutCi.junit)

        val files = RunReport.write(result(), context(ci = true), tmp, Redactor.NONE)
        val junit = files.junit!!.readText()
        assertTrue(junit.contains("""<testsuite name="testigo" tests="3" failures="2" errors="0" time="122.5" timestamp="2026-10-16T21:30:00">"""), junit)
        assertTrue(junit.contains("""<testcase name="registro" classname="testigo.registro" time="52.0"/>"""), junit)
        assertTrue(junit.contains("""<failure message="crash de la app: java.lang.IllegalStateException: boom">"""), junit)
    }

    @Test
    fun `junit es XML valido aunque el motivo traiga caracteres que XML no admite`() {
        val junit = RunReport.junit(result().copy(flows = listOf(flow("login", FlowStatus.FAILED, reason = "a\u0000b\uFFFFc\uFFFEd <e> ñ"))))

        val failure = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(junit.byteInputStream()).getElementsByTagName("failure").item(0)
        assertEquals("abcd <e> ñ", failure.textContent)
    }

    @Test
    fun `junit sigue siendo XML valido con --redact, y dice si la corrida se corto`() {
        val reasons = listOf("401 con Authorization: abc123", "User(email=qa@test.com, token=abc123", "password=\"abc123", "{\"token\":\"abc123", "un test más")
        val redactor = Redactor(RedactRules.DEFAULT, mapOf("AMBIENTE" to "test", "PARTE" to "failure"))
        val aborted = result().copy(flows = reasons.map { flow("login", FlowStatus.FAILED, reason = it) }, aborted = "el dispositivo pide un PIN", notRun = 2)

        val junit = RunReport.junit(aborted, redactor)

        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(junit.byteInputStream())
        assertEquals(reasons.size, document.getElementsByTagName("failure").length)
        assertEquals("el dispositivo pide un PIN", document.getElementsByTagName("error").item(0).textContent)
        assertEquals(document.getElementsByTagName("testcase").length.toString(), document.documentElement.getAttribute("tests"))
        assertFalse("abc123" in junit || "qa@test.com" in junit, junit)
    }

    @Test
    fun `metadata dice que falto del logcat y del video, y una variable no cambia sus claves`() {
        val partial = result().copy(flows = listOf(flow("login", FlowStatus.PASSED).copy(logsNote = "sin logcat", videoNote = "sin video")))

        val files = RunReport.write(partial, context(), tmp, Redactor(RedactRules.DEFAULT, mapOf("SECCION" to "flows")))

        val login = ((Json.parse(files.metadata.readText()) as Map<*, *>)["flows"] as List<*>).single() as Map<*, *>
        assertEquals(listOf("sin logcat", "sin video"), listOf(login["logs_note"], login["video_note"]))
    }

    @Test
    fun `una evidencia sanitizada con imagenes dice que hay que mirarlas`() {
        fun status(vararg unscanned: String) = RunReport.summary(
            result(sanitized = true).copy(flows = listOf(flow("login", FlowStatus.PASSED).copy(unscanned = unscanned.map(Path::of)))),
            context(),
            tmp,
        ).lines().single { it.startsWith("Evidencia sanitizada") }

        assertEquals("Evidencia sanitizada (`--redact`), sin hallazgos en el leak scan.", status())
        assertEquals(
            "Evidencia sanitizada (`--redact`), sin hallazgos en el leak scan. Trae 2 imágenes o videos, que no se pueden enmascarar: míralos antes de compartirla.",
            status("timeout.png", "video.mp4"),
        )
    }

    @Test
    fun `con --redact el resumen tambien sale sanitizado`() {
        val leaky = result().copy(flows = listOf(flow("login", FlowStatus.FAILED, reason = "token eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJxYSJ9.c2lnbmF0dXJh")))

        val files = RunReport.write(leaky, context(), tmp, Redactor(RedactRules.DEFAULT))

        assertFalse(files.summary.readText().contains("eyJ"))
        assertFalse(files.metadata.readText().contains("eyJ"))
    }

    @Test
    fun `lo que viene de la app no crea enlaces, menciones ni formato en GitHub`() {
        val alert = serverError.copy(method = "GET", path = "/v1/users/@me/<id>/a|b")
        val summary = RunReport.summary(
            result().copy(
                repeat = 2,
                flows = listOf(
                    flow("login", FlowStatus.FAILED, network(alert), reason = "Element not found: <details> de @octocat `x` #7").copy(attempt = 2),
                    flow("*pago*", FlowStatus.PASSED, network(serverError)),
                ),
            ),
            context(),
            tmp,
        )

        assertTrue("- **login (ronda 2)**: ``Element not found: <details> de @octocat `x` #7``\n" in summary, summary)
        assertTrue("| ronda 2: `GET /v1/users/@me/<id>/a\\|b → 500` |" in summary, summary)
        assertTrue("| GET | `/v1/users/@me/<id>/a\\|b` | 500 |" in summary, summary)
        assertTrue("### Alertas de red · login (ronda 2)\n" in summary, summary)
        assertTrue("| `*pago*` |" in summary, summary)
        // Lo que no molesta queda como estaba.
        assertTrue("ronda 1: PUT /profile → 500" in summary, summary)
        assertFalse(Regex("""#\d""").containsMatchIn(summary.replace("#7``", "")), summary)
    }

    @Test
    fun `una variable igual a un estado o a una duracion no los borra del resumen`() {
        val redactor = Redactor(RedactRules.DEFAULT, mapOf("COD" to "500", "MS" to "640", "TICKET" to "PROJ-123", "RUTA" to "profile"))

        val summary = RunReport.write(result(sanitized = true), context(), tmp, redactor).summary.readText()

        assertTrue("| PUT | /**** | 500 | 1 | 640 ms |" in summary || "| PUT | `/****` | 500 | 1 | 640 ms |" in summary, summary)
        assertTrue("`****` · a1b2c3d" in summary, summary)
        assertFalse("PROJ-123 ·" in summary, summary)
    }

    @Test
    fun `los datos posibles van en metadata y en el resumen, sin cambiar el estado de la evidencia`() {
        val possible = listOf(Leak(Path.of("logcat.txt"), 12, "posible clave password"), Leak(Path.of("network.txt"), 3, "base64 con email"))
        val base = result(sanitized = true)
        val result = base.copy(
            flows = listOf(flow("login", FlowStatus.PASSED).copy(dir = base.dir.resolve("login"), possibleLeaks = possible, unscanned = listOf(Path.of("video.mp4")))),
        )

        val metadata = RunReport.metadata(result, context(), tmp)
        val login = (metadata["flows"] as List<*>).single() as Map<*, *>
        assertEquals(
            listOf(mapOf("file" to "logcat.txt", "line" to 12, "rule" to "posible clave password"), mapOf("file" to "network.txt", "line" to 3, "rule" to "base64 con email")),
            login["possible_leaks"],
        )
        assertEquals(emptyList<Any>(), login["leaks"])
        assertEquals(ExitCode.OK.code, metadata["exit_code"])

        val summary = RunReport.summary(result, context(), tmp)
        assertTrue("Evidencia sanitizada (`--redact`), sin hallazgos seguros en el leak scan. Trae 1 imagen o video" in summary, summary)
        assertTrue(" Trae 2 datos posibles, sin confirmar: míralos antes de compartirla (`login/logcat.txt:12`, `login/network.txt:3`)." in summary, summary)
    }
}
