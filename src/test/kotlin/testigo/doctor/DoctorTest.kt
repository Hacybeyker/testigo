package testigo.doctor

import testigo.BuildInfo
import testigo.TestigoException
import testigo.ExitCode
import testigo.artifact.TestApks
import testigo.artifact.TestApks.Entry
import testigo.artifact.TestApks.elf
import testigo.cli.DoctorRenderer
import testigo.config.AppConfig
import testigo.config.LoadedProject
import testigo.config.MaestroConfig
import testigo.config.NetworkConfig
import testigo.config.NetworkMode
import testigo.config.ProjectConfig
import testigo.config.SigningConfig
import testigo.maestro.FlowHeader
import testigo.maestro.FlowHeaderReader
import testigo.maestro.MaestroNotStarting
import testigo.policy.FlowProblem
import testigo.policy.FlowVariable
import testigo.policy.FlowWarning
import testigo.policy.LintResult
import testigo.process.CommandResult
import testigo.process.CommandRunner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.sql.DriverManager
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.writeText
import kotlin.time.Duration

class DoctorTest {

    @TempDir
    lateinit var tmp: Path

    private val pkg = "com.empresa.app"

    /** adb, aapt2 y el java de JAVA_HOME de mentira, con un dispositivo y la app instalada y debuggable. */
    private inner class FakeTools : CommandRunner {
        var javaSpec = "21"
        var javaVersion = "21.0.8"
        var devices = "List of devices attached\nabc123  device usb:1 product:x model:2201117TG device:y\n"
        var installed = true
        var runAs: CommandResult = ok("uid=10234(u0_a234) gid=10234(u0_a234)\n")
        var databases = "chucker.db\nchucker.db-shm\nchucker.db-wal\n"
        var databasesError = ""
        var root = false
        var qemu = ""
        var envIgnored = true
        var envTracked = false
        var miui = ""
        var hyperOs = ""
        var adbInstall = ""
        var pageSize = "4096"
        var adbVersion: CommandResult = ok("Android Debug Bridge version 1.0.41\nVersion 36.0.0-13206524\nInstalled as /sdk/platform-tools/adb\n")
        var aapt2Version: CommandResult = ok("Android Asset Packaging Tool (aapt) 2.19-13193326\n")
        var user = 0
        var health = "/dev/block/dm-44 6082144 848196 5091736 15% /data\n1800000\n  mStayOn=false\n"
        val commands = mutableListOf<List<String>>()

        override fun run(command: List<String>, timeout: Duration): CommandResult {
            commands += command
            val program = command.first()
            val args = command.drop(1)
            return when {
                program.endsWith("/bin/java") && args.first() == "-XshowSettings:properties" -> CommandResult(
                    0,
                    "",
                    "Property settings:\n    java.home = /opt/jdk\n    java.specification.version = $javaSpec\n    java.version = $javaVersion\n",
                )
                args.firstOrNull() == "-jar" && "dump" in args -> ok(
                    "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\" package=\"$pkg\" " +
                        "android:versionCode=\"70\" android:versionName=\"7.0.0-qa\"><application android:debuggable=\"true\"/></manifest>",
                )
                program.endsWith("/adb") -> adb(args.let { if (it.first() == "-s") it.drop(2) else it })
                program.endsWith("/aapt2") && args == listOf("version") -> aapt2Version
                program.endsWith("/aapt2") -> ok("package: name='$pkg' versionCode='70' versionName='7.0.0-qa'\napplication-debuggable\n")
                program == "git" && "rev-parse" in args -> ok("true\n")
                program == "git" && "check-ignore" in args -> CommandResult(if (envIgnored && !envTracked) 0 else 1, "", "")
                program == "git" && "ls-files" in args -> CommandResult(if (envTracked) 0 else 1, "", "")
                else -> error("comando inesperado: $command")
            }
        }

        private fun adb(args: List<String>): CommandResult = when (args.first()) {
            "version" -> adbVersion
            "devices" -> ok(devices)
            "shell" -> when (val shell = args[1]) {
                "getprop ro.product.model; getprop ro.build.version.release; getprop ro.build.version.sdk; am get-current-user" -> ok("2201117TG\n13\n33\n$user\n")
                "am get-current-user" -> ok("$user\n")
                "dumpsys package $pkg" -> if (installed) {
                    ok("Packages:\n  Package [$pkg] (abc):\n    userId=10234\n    versionCode=70 minSdk=24\n    versionName=7.0.0-qa\n")
                } else {
                    ok("Unable to find package: $pkg\n")
                }
                "run-as $pkg id", "run-as $pkg --user 10 id" -> runAs
                "id -u; getprop ro.kernel.qemu; getprop ro.boot.qemu; getprop ro.hardware" -> ok((if (root) "0" else "2000") + "\n\n$qemu\nqcom\n")
                "id -u" -> ok(if (root) "0\n" else "2000\n")
                "getprop ro.miui.ui.version.name; getprop ro.mi.os.version.name; getprop persist.security.adbinstall" ->
                    ok("$miui\n$hyperOs\n$adbInstall\n")
                "df -k /data; settings get system screen_off_timeout; dumpsys power | grep mStayOn=" -> ok(health)
                "getconf PAGE_SIZE; getprop ro.product.cpu.abi" -> ok("$pageSize\narm64-v8a\n")
                "run-as $pkg ls databases", "run-as $pkg --user 10 ls databases", "ls /data/data/$pkg/databases" -> if (databasesError.isEmpty()) ok(databases) else CommandResult(1, "", databasesError)
                else -> error("shell inesperado: $shell")
            }
            else -> error("adb inesperado: $args")
        }
    }

    private fun ok(stdout: String) = CommandResult(0, stdout, "")

    private fun file(relative: String): Path = tmp.resolve(relative).also { it.parent.createDirectories(); it.writeText("x") }

    private val env by lazy {
        file("jdk/bin/java")
        file("sdk/platform-tools/adb")
        file("sdk/build-tools/36.1.0/aapt2")
        file("home/.maestro/bin/maestro")
        mapOf("JAVA_HOME" to tmp.resolve("jdk").toString(), "ANDROID_HOME" to tmp.resolve("sdk").toString(), "PATH" to "")
    }

    private fun project(
        maestro: String? = "2.11.0",
        capture: NetworkMode? = null,
        hosts: List<String> = emptyList(),
        artifact: String = "../app/build/outputs/apk/qa/app-qa.apk",
    ): LoadedProject {
        file("suite/flows/home.yaml")
        file("suite/flows/perfil/cerrar_sesion.yaml")
        file("app/build/outputs/apk/qa/app-qa.apk")
        val config = ProjectConfig(
            app = AppConfig(artifact = artifact),
            maestro = MaestroConfig(version = maestro),
            network = NetworkConfig(capture = capture, hosts = hosts),
        )
        return LoadedProject(config, tmp.resolve("suite/testigo.yaml"), tmp.resolve("suite"))
    }

    /** Base de Chucker en el "dispositivo", con las columnas que se indiquen y dos llamadas. */
    private fun chuckerDb(columns: List<String> = listOf("requestDate", "method", "url", "host", "path", "responseCode", "requestBody", "responseBody")): Path {
        val db = tmp.resolve("device/chucker.db").also { it.parent.createDirectories(); it.deleteIfExists() }
        DriverManager.getConnection("jdbc:sqlite:$db").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE transactions (id INTEGER PRIMARY KEY, ${columns.joinToString { "$it TEXT" }})")
                statement.executeUpdate("INSERT INTO transactions (${columns.first()}) VALUES ('1')")
                statement.executeUpdate("INSERT INTO transactions (${columns.first()}) VALUES ('2')")
            }
        }
        return db
    }

    private fun doctor(
        tools: FakeTools = FakeTools(),
        load: () -> LoadedProject = { project() },
        maestroVersion: String? = "2.11.0",
        maestroProblem: TestigoException? = null,
        db: Path? = chuckerDb(),
        environment: Map<String, String> = env,
        linter: (List<Path>, List<FlowVariable>) -> LintResult = { flows, _ -> LintResult(flows, emptyList()) },
        appHome: Path? = null,
    ) = Doctor(
        loadProject = load,
        device = null,
        headerReader = FlowHeaderReader { FlowHeader(name = it.fileName.toString().removeSuffix(".yaml")) },
        cwd = tmp,
        env = environment,
        home = tmp.resolve("home"),
        osName = "Linux",
        runner = tools,
        maestroVersion = { maestroProblem?.let { throw it } ?: maestroVersion },
        bundletoolJar = { file("runner/tools/bundletool-all-1.18.3.jar") },
        copy = { command, target ->
            val name = command.last().substringAfterLast('/')
            if (db != null && name == "chucker.db") {
                Files.copy(db, target, StandardCopyOption.REPLACE_EXISTING)
                true
            } else {
                false
            }
        },
        linter = linter,
        appHome = appHome,
        arch = "amd64",
    ).run()

    private fun DoctorReport.check(name: String): Check = sections.flatMap { it.checks }.single { it.name == name }

    @Test
    fun `con todo en orden no hay problemas ni avisos y termina con 0`() {
        val report = doctor()
        println(DoctorRenderer.HEADER + report.sections.joinToString("") { DoctorRenderer.section(it) } + "\n" + DoctorRenderer.summary(report))

        assertEquals(listOf("Herramientas", "Dispositivo", "Proyecto · suite/testigo.yaml"), report.sections.map { it.title })
        assertEquals(
            listOf("testigo", "Java", "Maestro", "Fijada", "adb", "aapt2", "bundletool", "Conectado", "Flows", "Build", "Instalada", "run-as", "Chucker"),
            report.sections.flatMap { it.checks }.map { it.name },
        )
        assertEquals(emptyList<Check>(), report.sections.flatMap { it.checks }.filter { it.status != CheckStatus.OK })
        assertEquals("21.0.8 · JAVA_HOME · /opt/jdk", report.check("Java").detail)
        assertEquals("2.11.0 · ~/.maestro/bin/maestro", report.check("Maestro").detail)
        assertEquals("36.0.0 · ${tmp.resolve("sdk/platform-tools/adb")}", report.check("adb").detail)
        assertEquals("abc123 · 2201117TG · Android 13 (API 33)", report.check("Conectado").detail)
        assertEquals("2 flows en flows/ · cumplen la política local-only", report.check("Flows").detail)
        assertEquals("$pkg · 7.0.0-qa (70) · APK · debuggable", report.check("Build").detail)
        assertEquals("chucker.db · 2 transacciones · esquema compatible", report.check("Chucker").detail)
        assertEquals(ExitCode.OK, report.exitCode)
        assertEquals("Todo listo para testigo run.", DoctorRenderer.summary(report))
    }

    @Test
    fun `dice la version de testigo y como se instalo`() {
        val cli = tmp.resolve("home/.testigo/cli")
        val old = cli.resolve("0.2.0").createDirectories()
        val active = cli.resolve("0.3.0").createDirectories()
        Files.createSymbolicLink(cli.resolve("current"), Path.of("0.3.0"))
        val manual = tmp.resolve("home/herramientas/testigo-0.2.0").createDirectories()

        fun detail(app: Path?): String {
            val check = doctor(appHome = app).check("testigo")
            assertEquals(CheckStatus.OK, check.status)
            return check.detail.removePrefix("${BuildInfo.VERSION} · ")
        }
        assertEquals("instalado con install.sh · ~/.testigo/cli/0.3.0", detail(active))
        assertEquals("instalado con install.sh, pero la versión activa es 0.3.0 · ~/.testigo/cli/0.2.0", detail(old))
        assertEquals("instalado a mano · ~/herramientas/testigo-0.2.0", detail(manual))
        assertEquals("sin instalar: corre desde el código", detail(null))
    }

    @Test
    fun `si setup configuro la terminal, avisa cuando su entorno quedo viejo`() {
        val active = tmp.resolve("home/.testigo/cli/0.6.0").createDirectories()
        val report = doctor(appHome = active, environment = env + mapOf("SHELL" to "/bin/zsh", "HOME" to tmp.resolve("home").toString()))
        assertTrue(report.sections.first().checks.none { it.name == "Terminal" }, "sin env.sh, la terminal la configuró la persona")

        file("home/.testigo/env.sh")
        val terminal = doctor(appHome = active, environment = env + mapOf("SHELL" to "/bin/zsh", "HOME" to tmp.resolve("home").toString())).check("Terminal")
        assertEquals(CheckStatus.WARN, terminal.status)
        assertTrue("testigo setup" in terminal.fix.orEmpty(), terminal.toString())
    }

    @Test
    fun `Java menor a 17 es un problema`() {
        val tools = FakeTools().apply {
            javaSpec = "11"
            javaVersion = "11.0.22"
        }
        val report = doctor(tools)

        val java = report.check("Java")
        assertEquals(CheckStatus.FAIL, java.status)
        assertEquals("11.0.22 · JAVA_HOME · /opt/jdk", java.detail)
        assertTrue(java.fix!!.contains("Java 17 o más"), java.fix)
        assertEquals(ExitCode.ENVIRONMENT, report.exitCode)
        assertEquals("1 problema: corrige el problema antes de testigo run.", DoctorRenderer.summary(report))
    }

    @Test
    fun `JAVA_HOME sin bin java es un problema`() {
        val report = doctor(environment = env + ("JAVA_HOME" to tmp.resolve("no-existe").toString()))

        assertEquals(CheckStatus.FAIL, report.check("Java").status)
        assertTrue(report.check("Java").detail.startsWith("JAVA_HOME apunta a una carpeta sin bin/java"))
    }

    @Test
    fun `una version de Maestro distinta a la fijada es un aviso, y sin version fijada tambien`() {
        val distinta = doctor(maestroVersion = "2.10.0").check("Fijada")
        assertEquals(CheckStatus.WARN, distinta.status)
        assertEquals("testigo.yaml fija 2.11.0, pero tienes 2.10.0", distinta.detail)
        val otroArchivo = doctor(load = { project().copy(file = tmp.resolve("suite/testigo-qa.yaml")) }, maestroVersion = "2.10.0")
        assertEquals("testigo-qa.yaml fija 2.11.0, pero tienes 2.10.0", otroArchivo.check("Fijada").detail, "con --config dice qué archivo")

        val report = doctor(load = { project(maestro = null) })
        assertEquals(CheckStatus.WARN, report.check("Fijada").status)
        assertEquals("Agrega maestro.version: \"2.11.0\" para que todo el equipo use la misma.", report.check("Fijada").fix)
        assertEquals(ExitCode.OK, report.exitCode, "un aviso no cambia el código de salida")
        assertEquals("Listo para testigo run, con 1 aviso.", DoctorRenderer.summary(report))
    }

    @Test
    fun `sin Maestro es un problema y el arreglo instala la version fijada`() {
        check(env.isNotEmpty())
        tmp.resolve("home/.maestro/bin/maestro").deleteIfExists()
        val maestro = doctor().check("Maestro")

        assertEquals(CheckStatus.FAIL, maestro.status)
        assertEquals(
            "Instálalo con testigo setup desde esta carpeta: instala la 2.11.0, la de testigo.yaml.",
            maestro.fix,
        )
    }

    @Test
    fun `un Maestro que no arranca es un problema, y se dice por que`() {
        val broken = doctor(maestroProblem = MaestroNotStarting("terminó con código 1: Error: Could not find or load main class")).check("Maestro")
        assertEquals(CheckStatus.FAIL, broken.status)
        assertEquals("~/.maestro/bin/maestro no arranca: terminó con código 1: Error: Could not find or load main class", broken.detail)
        assertTrue("testigo setup" in broken.fix.orEmpty(), broken.fix)

        val slow = doctor(maestroProblem = TestigoException("no respondió en 60 s")).check("Maestro")
        assertEquals(CheckStatus.WARN to "versión desconocida (no respondió en 60 s) · ~/.maestro/bin/maestro", slow.status to slow.detail)
    }

    @Test
    fun `adb y aapt2 que estan pero no corren son un problema`() {
        val report = doctor(FakeTools().apply {
            adbVersion = CommandResult(1, "", "adb: cannot execute binary file")
            aapt2Version = CommandResult(1, "", "aapt2: cannot execute binary file")
        })

        listOf("adb", "aapt2").forEach { tool ->
            val check = report.check(tool)
            assertEquals(CheckStatus.FAIL, check.status)
            assertTrue("no arranca: $tool: cannot execute binary file" in check.detail, check.detail)
        }
        assertEquals("sin revisar: falta adb", report.check("Dispositivo").detail)
    }

    @Test
    fun `sin build-tools falta aapt2 y el APK queda sin leer`() {
        check(env.isNotEmpty())
        tmp.resolve("sdk/build-tools/36.1.0/aapt2").deleteIfExists()
        val report = doctor()

        assertEquals(CheckStatus.FAIL, report.check("aapt2").status)
        assertEquals("no hay Android SDK Build-Tools", report.check("aapt2").detail)
        assertEquals(CheckStatus.SKIP, report.check("Build").status)
        assertEquals("sin revisar: no sé el package de la app", report.check("run-as").detail)
        assertEquals(ExitCode.ENVIRONMENT, report.exitCode)
    }

    @Test
    fun `un AAB necesita app signing o la debug key para instalarse`() {
        file("app/build/outputs/bundle/qa/app-qa.aab")
        val aab = { project(artifact = "../app/build/outputs/bundle/qa/app-qa.aab") }

        val sinClave = doctor(load = aab)
        assertEquals("$pkg · 7.0.0-qa (70) · AAB · debuggable", sinClave.check("Build").detail)
        assertEquals(CheckStatus.FAIL, sinClave.check("Firma").status)
        assertTrue(sinClave.check("Firma").fix!!.contains("keytool -genkeypair"), sinClave.check("Firma").fix)

        file("home/.android/debug.keystore")
        val conClave = doctor(load = aab).check("Firma")
        assertEquals(CheckStatus.OK, conClave.status)
        assertEquals("debug key · ~/.android/debug.keystore", conClave.detail)

        file("suite/qa.jks")
        val signed = { aab().let { it.copy(config = it.config.copy(app = it.config.app.copy(signing = SigningConfig("qa.jks", "qa", "TESTIGO_KS_PASS")))) } }
        val sinVariable = doctor(load = signed).check("Firma")
        assertEquals(CheckStatus.WARN, sinVariable.status)
        assertTrue("falta la variable TESTIGO_KS_PASS" in sinVariable.detail, sinVariable.detail)
        file("suite/.env.testigo").writeText("TESTIGO_KS_PASS=secreta\n")
        assertEquals("app.signing · suite/qa.jks (qa)", doctor(load = signed).check("Firma").detail)
    }

    @Test
    fun `un env testigo que run no puede leer es un problema, sin mostrar valores`() {
        val env = file("suite/.env.testigo")
        env.writeText("USER=qa\nPASSWORD hunter2\n")
        val roto = doctor()
        assertEquals(CheckStatus.FAIL, roto.check(".env.testigo").status)
        assertEquals("suite/.env.testigo, línea 2: se esperaba KEY=VALOR", roto.check(".env.testigo").detail)
        assertEquals(ExitCode.ENVIRONMENT, roto.exitCode)

        env.writeText("PASSWORD=\${http.get('https://x.example/hunter2')}\n")
        val expresion = doctor().check(".env.testigo")
        assertEquals(CheckStatus.FAIL, expresion.status, "testigo run termina con código 3")
        assertTrue("`PASSWORD` trae una expresión" in expresion.detail && "hunter2" !in "$expresion", "$expresion")

        env.writeText("PASSWORD=hunter2 # la de qa\n")
        val dudoso = doctor().check(".env.testigo")
        assertEquals(CheckStatus.WARN, dudoso.status)
        assertTrue("línea 1" in dudoso.detail && "hunter2" !in dudoso.detail + dudoso.fix, "$dudoso")
    }

    @Test
    fun `run-as que falla es un problema con Chucker y un aviso sin red`() {
        val notDebuggable = CommandResult(1, "", "run-as: package not debuggable: $pkg\n")
        val report = doctor(FakeTools().apply { runAs = notDebuggable })

        val failed = report.check("run-as")
        assertEquals(CheckStatus.FAIL, failed.status)
        assertEquals("falla: run-as: package not debuggable: $pkg", failed.detail)
        assertTrue(failed.fix!!.startsWith("La app instalada no es debuggable"), failed.fix)
        assertEquals("sin revisar: hace falta run-as", report.check("Chucker").detail)

        val conRoot = doctor(FakeTools().apply { runAs = notDebuggable; root = true })
        assertEquals(CheckStatus.OK, conRoot.check("run-as").status)
        assertTrue(conRoot.check("run-as").detail.endsWith("pero adbd corre como root: la base se lee con adb root"), conRoot.check("run-as").detail)
        assertEquals("chucker.db · 2 transacciones · esquema compatible", conRoot.check("Chucker").detail)

        val sinRed = doctor(FakeTools().apply { runAs = notDebuggable }, load = { project(capture = NetworkMode.NONE) })
        assertEquals(CheckStatus.WARN, sinRed.check("run-as").status)
        assertEquals("network.capture: none", sinRed.check("Chucker").detail)
        assertEquals(ExitCode.OK, sinRed.exitCode)
    }

    @Test
    fun `con el proxy dice que le falta al dispositivo o al build, y no pide Chucker`() {
        fun proxy(hosts: List<String> = listOf("api.example.com"), tools: FakeTools = FakeTools()) =
            doctor(tools, load = { project(capture = NetworkMode.PROXY, hosts = hosts) }, db = null).also { report ->
                assertTrue(report.sections.flatMap { it.checks }.none { it.name == "Chucker" || it.status == CheckStatus.FAIL })
            }.check("Proxy")

        assertEquals("falta network.hosts: en un teléfono solo se leen esos dominios", proxy(hosts = emptyList()).detail)
        assertEquals("el certificado de testigo se crea en la primera corrida con red", proxy(hosts = emptyList(), tools = FakeTools().apply { qemu = "1" }).detail)
        assertEquals(CheckStatus.OK, proxy(tools = FakeTools().apply { root = true }).status)

        testigo.network.proxy.CertificateAuthority.load(tmp.resolve("home/.testigo/proxy"))
        val missing = proxy()
        assertTrue("todavía no leyó HTTPS" in missing.detail && "push ~/.testigo/proxy/testigo-ca.crt" in missing.fix.orEmpty(), missing.toString())
    }

    @Test
    fun `una base de Chucker con otro esquema es un problema, y sin base es un aviso`() {
        val otroEsquema = doctor(db = chuckerDb(listOf("requestDate", "method", "url"))).check("Chucker")
        assertEquals(CheckStatus.FAIL, otroEsquema.status)
        assertEquals(
            "chucker.db · a la tabla transactions le faltan host, path, responseCode, requestBody, responseBody",
            otroEsquema.detail,
        )

        val sinBase = doctor(FakeTools().apply { databases = "otra.db\n" }).check("Chucker")
        assertEquals(CheckStatus.WARN, sinBase.status)
        assertEquals("todavía no hay base de Chucker en $pkg", sinBase.detail)

        val sinAbrir = doctor(FakeTools().apply { databasesError = "ls: databases: No such file or directory\n" })
        assertEquals(CheckStatus.WARN, sinAbrir.check("Chucker").status, "una app recién instalada todavía no tiene databases/")
        assertEquals(ExitCode.OK, sinAbrir.exitCode)
        val sinPermiso = doctor(FakeTools().apply { databasesError = "ls: databases: Permission denied\n" }).check("Chucker")
        assertEquals("no pude listar databases/: ls: databases: Permission denied", sinPermiso.detail)
    }

    @Test
    fun `sin dispositivo no revisa la app instalada, y con la app sin instalar tampoco run-as`() {
        val report = doctor(FakeTools().apply { devices = "List of devices attached\n\n" })
        assertEquals(CheckStatus.FAIL, report.check("Conectado").status)
        assertTrue(report.check("Conectado").detail.startsWith("No hay dispositivos conectados"))
        assertEquals("sin revisar: no hay dispositivo", report.check("Instalada").detail)

        val sinInstalar = doctor(FakeTools().apply { installed = false })
        assertEquals(CheckStatus.WARN, sinInstalar.check("Instalada").status)
        assertEquals("sin revisar: la app no está instalada", sinInstalar.check("run-as").detail)
        assertEquals("sin revisar: no hay dispositivo", report.check("run-as").detail)
        assertEquals(ExitCode.OK, sinInstalar.exitCode)
    }

    @Test
    fun `sin testigo yaml solo revisa herramientas y dispositivo, y uno invalido es un problema`() {
        val sinProyecto = doctor(load = { LoadedProject(ProjectConfig(), null, tmp) })
        assertEquals(listOf("testigo.yaml"), sinProyecto.sections.last().checks.map { it.name })
        assertEquals(CheckStatus.WARN, sinProyecto.check("testigo.yaml").status)
        assertTrue(sinProyecto.sections.flatMap { it.checks }.none { it.name == "Fijada" })
        assertEquals("La máquina está lista, con 1 aviso. Para testigo run falta la suite: créala con testigo init.", DoctorRenderer.summary(sinProyecto))

        val invalido = doctor(load = { throw TestigoException("testigo.yaml, línea 3, columna 1: clave desconocida 'netwrok'") })
        assertEquals(CheckStatus.FAIL, invalido.check("testigo.yaml").status)
        assertEquals(ExitCode.ENVIRONMENT, invalido.exitCode)

        val varios = doctor(load = { throw TestigoException("suite/testigo.yaml tiene errores:\n  - video.bitrate_mbps debe estar entre 4 y 8: 99\n  - alerts.slow_ms debe ser mayor que 0") })
        assertEquals("suite/testigo.yaml tiene errores:", varios.check("testigo.yaml").detail)
        assertEquals(
            "video.bitrate_mbps debe estar entre 4 y 8: 99; alerts.slow_ms debe ser mayor que 0. Sin eso, testigo run falla igual.",
            varios.check("testigo.yaml").fix,
        )
        assertTrue("testigo.yaml suite/testigo.yaml" in DoctorRenderer.section(varios.sections.last()), "el nombre no se pega al mensaje")
    }

    @Test
    fun `avisa si los usuarios de prueba de env testigo no estan en el gitignore`() {
        file("suite/.env.testigo").writeText("USER=qa\n")
        assertEquals(CheckStatus.OK, doctor().check(".gitignore").status)
        val tracked = doctor(FakeTools().apply { envTracked = true }).check(".gitignore")
        assertTrue("está versionado en git" in tracked.detail && "git rm --cached .env.testigo" in tracked.fix.orEmpty(), "$tracked")

        val report = doctor(FakeTools().apply { envIgnored = false })
        assertEquals(CheckStatus.WARN, report.check(".gitignore").status)
        assertEquals("Agrega .env.testigo al .gitignore de la suite.", report.check(".gitignore").fix)
    }

    @Test
    fun `nunca instala, desinstala ni escribe en el dispositivo`() {
        val tools = FakeTools()
        doctor(tools)
        val adb = tools.commands.filter { it.first().endsWith("/adb") }.map { it.joinToString(" ") }
        assertTrue(adb.none { " install" in it || " uninstall" in it || " push" in it || " rm " in it || "logcat -c" in it }, adb.toString())
    }

    @Test
    fun `en un Xiaomi avisa si Instalar via USB no esta activado, y fuera de Xiaomi no dice nada`() {
        val off = doctor(FakeTools().apply { miui = "V140"; adbInstall = "0" }).check("Xiaomi")
        assertEquals(CheckStatus.WARN, off.status)
        assertEquals("MIUI V140 · «Instalar vía USB» desactivado: cada instalación espera que toques Instalar en el teléfono", off.detail)
        assertTrue(off.fix!!.contains("INSTALL_FAILED_USER_RESTRICTED"), off.fix)

        val on = doctor(FakeTools().apply { miui = "V816"; hyperOs = "OS1.0"; adbInstall = "1" })
        assertEquals(CheckStatus.OK, on.check("Xiaomi").status)
        assertEquals("HyperOS 1.0 · «Instalar vía USB» activado", on.check("Xiaomi").detail)
        assertEquals(listOf("Conectado", "Xiaomi"), on.sections[1].checks.map { it.name })

        val unknown = doctor(FakeTools().apply { miui = "V140" }).check("Xiaomi")
        assertEquals(CheckStatus.WARN, unknown.status)
        assertTrue(unknown.detail.endsWith("no pude saber si «Instalar vía USB» está activado"), unknown.detail)

        assertTrue(doctor().sections.flatMap { it.checks }.none { it.name == "Xiaomi" })
    }

    @Test
    fun `dice cuanto ocupan los APKs generados desde AAB, si hay`() {
        assertTrue(doctor().sections.flatMap { it.checks }.none { it.name == "Caché" })

        file("home/.testigo/cache/apks/a.apks")
        val cache = doctor().check("Caché")
        assertEquals(CheckStatus.OK, cache.status)
        assertEquals("1 conversión de AAB a APKs · 0 MB de 2048 MB como máximo · ~/.testigo/cache/apks", cache.detail)
    }

    @Test
    fun `con otro usuario en pantalla revisa la app y la base de ese usuario`() {
        val tools = FakeTools().apply { user = 10 }

        val report = doctor(tools)

        assertTrue(report.check("Conectado").detail.endsWith("· usuario 10"), report.check("Conectado").detail)
        assertEquals(CheckStatus.OK, report.check("run-as").status)
        assertTrue(tools.commands.none { it.last().startsWith("run-as $pkg id") }, "nada se lee del usuario principal")
    }

    @Test
    fun `avisa si al dispositivo le queda poco espacio o apaga pronto la pantalla`() {
        val report = doctor(FakeTools().apply { health = "/dev/block/dm-44 6082144 5919956 19976 100% /data\n30000\n  mStayOn=false\n" })

        assertEquals(listOf("Conectado", "Espacio", "Pantalla"), report.sections[1].checks.map { it.name })
        assertEquals(CheckStatus.WARN, report.check("Espacio").status)
        assertTrue(report.check("Pantalla").fix!!.contains("adb -s abc123 shell settings put system screen_off_timeout"), report.check("Pantalla").fix)
    }

    @Test
    fun `con paginas de 16 KB avisa si el build trae libs nativas sin alinear, y con 4 KB no dice nada`() {
        val apk = tmp.resolve("app/build/outputs/apk/qa/app-qa.apk")
        val load = {
            project().also {
                TestApks.write(apk, listOf(Entry("lib/arm64-v8a/libok.so", elf(16_384)), Entry("lib/arm64-v8a/libvieja.so", elf(4_096))))
            }
        }

        val check = doctor(FakeTools().apply { pageSize = "16384" }, load = load).check("16 KB")
        assertEquals(CheckStatus.WARN, check.status)
        assertEquals(
            "páginas de 16 KB y 1 de 2 libs nativas de arm64-v8a sin alinear (libvieja.so): " +
                "Android muestra «Android App Compatibility» sobre la app en cada flow",
            check.detail,
        )
        assertTrue(check.fix!!.contains("4 KB"), check.fix)

        val aligned = {
            project().also { TestApks.write(apk, listOf(Entry("lib/arm64-v8a/libok.so", elf(16_384)))) }
        }
        val ok = doctor(FakeTools().apply { pageSize = "16384" }, load = aligned).check("16 KB")
        assertEquals(CheckStatus.OK, ok.status)
        assertEquals("páginas de 16 KB · 1 lib nativa alineada", ok.detail)

        assertTrue(doctor(load = load).sections.flatMap { it.checks }.none { it.name == "16 KB" })
    }

    @Test
    fun `lee la version de Java de cualquier formato`() {
        assertEquals(8, JavaProbe.major("1.8"))
        assertEquals(8, JavaProbe.major("1.8.0_392"))
        assertEquals(11, JavaProbe.major("11"))
        assertEquals(21, JavaProbe.major("21.0.8"))
        assertEquals(22, JavaProbe.major("22-ea"))
        assertNull(JavaProbe.parse("Error: no se encontró java"))
        val java8 = JavaProbe.parse("Property settings:\n    java.home = /usr/lib/jvm/java-8/jre\n    java.specification.version = 1.8\n    java.version = 1.8.0_392\n")
        assertEquals(JavaSettings("1.8.0_392", "1.8", "/usr/lib/jvm/java-8/jre"), java8)
        assertEquals(8, java8!!.major)
    }

    @Test
    fun `un subflow sin la configuracion que exige Maestro es FAIL en Flows`() {
        val report = doctor(
            linter = { flows, _ ->
                LintResult(flows, emptyList(), listOf(FlowProblem(tmp.resolve("suite/flows/subflows/login.yaml"), null, "no empieza…", "Agrega al inicio:", listOf("---"))))
            },
        )

        val flows = report.check("Flows")
        assertEquals(CheckStatus.FAIL, flows.status)
        assertEquals("2 flows en flows/ · 1 archivo que Maestro no acepta", flows.detail)
        assertEquals("testigo run --dry-run dice cuál, la línea y cómo corregirlo.", flows.fix)
        assertEquals(ExitCode.ENVIRONMENT, report.exitCode)
    }

    @Test
    fun `los avisos de los flows salen con su lugar y su arreglo, hasta tres`() {
        file("suite/.env.testigo").writeText("USUARIO=ana\n")
        var received = emptyList<String>()
        val report = doctor(
            linter = { flows, variables ->
                received = variables.map { it.name }
                LintResult(flows, emptyList(), warnings = (1..5).map { FlowWarning(flows.first(), it, "usa \${V$it}, que no tiene valor", "Ponla en .env.testigo") })
            },
        )

        val checks = report.sections.flatMap { it.checks }.filter { it.name == "Flows" }
        assertEquals(listOf("USUARIO"), received)
        assertEquals(listOf(CheckStatus.OK) + List(4) { CheckStatus.WARN }, checks.map { it.status })
        assertTrue(checks[1].detail.endsWith(":1 usa \${V1}, que no tiene valor"), checks[1].detail)
        assertEquals("Ponla en .env.testigo.", checks[1].fix)
        assertEquals("y 2 avisos más", checks[4].detail)
        assertEquals(ExitCode.OK, report.exitCode)
    }
}
