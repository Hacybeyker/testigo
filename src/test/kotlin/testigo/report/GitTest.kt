package testigo.report

import testigo.process.CommandResult
import testigo.process.CommandRunner
import testigo.process.ProcessCommandRunner
import testigo.TestigoException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class GitTest {

    @TempDir
    lateinit var tmp: Path

    /** git simulado: [repos] son las carpetas que están en un repo; responde según el subcomando. */
    private class FakeGit(private val repos: Map<Path, String>, private val branch: String, private val status: String = "") : CommandRunner {
        val commands = mutableListOf<List<String>>()

        override fun run(command: List<String>, timeout: Duration): CommandResult {
            commands += command
            val dir = Path.of(command[command.indexOf("-C") + 1])
            val root = repos.entries.firstOrNull { dir.startsWith(it.key) } ?: return CommandResult(128, "", "fatal: not a git repository")
            return when (command.drop(command.indexOf("-C") + 2)) {
                listOf("rev-parse", "--show-toplevel") -> CommandResult(0, "${root.key}\n", "")
                listOf("symbolic-ref", "-q", "HEAD") -> if (branch == "HEAD") CommandResult(1, "", "") else CommandResult(0, "refs/heads/$branch\n", "")
                listOf("rev-parse", "--short=7", "HEAD") -> CommandResult(0, "${root.value}\n", "")
                listOf("status", "--porcelain") -> CommandResult(0, status, "")
                else -> CommandResult(1, "", "?")
            }
        }
    }

    @Test
    fun `toma el repo del artefacto, saca el ticket del branch y nunca escribe`() {
        val app = tmp.resolve("MiApp").createDirectories()
        val apkDir = app.resolve("app/build/outputs/apk/qa").createDirectories()
        val suite = tmp.resolve("suite").createDirectories()
        val git = FakeGit(mapOf(app to "a1b2c3d", suite to "9999999"), branch = "feature/PROJ-123-login", status = " M app/src/Main.kt\n")

        val info = Git.read(listOf(apkDir, suite), Regex("[A-Z]+-\\d+"), git)!!

        assertEquals(GitInfo("MiApp", "feature/PROJ-123-login", "a1b2c3d", dirty = true, ticket = "PROJ-123"), info)
        assertEquals("_PROJ-123_a1b2c3d", Git.runSuffix(info))
        assertEquals("MiApp · feature/PROJ-123-login · a1b2c3d · con cambios sin commit", info.label)
        assertEquals(true, git.commands.all { it.take(2) == listOf("git", "--no-optional-locks") })
    }

    @Test
    fun `si el artefacto no esta en un repo usa el de la suite, y sin repos no hay git`() {
        val suite = tmp.resolve("suite").createDirectories()
        val git = FakeGit(mapOf(suite to "9999999"), branch = "HEAD")

        val info = Git.read(listOf(tmp.resolve("descargas/app.apk"), suite), Regex("[A-Z]+-\\d+"), git)!!

        assertEquals(GitInfo("suite", null, "9999999", dirty = false, ticket = null), info)
        assertEquals("_9999999", Git.runSuffix(info))
        assertNull(Git.read(listOf(tmp.resolve("otro")), null, FakeGit(emptyMap(), "main")))
        assertEquals("", Git.runSuffix(null))
    }

    /** git de verdad: lo que el simulado da por hecho. Sin la configuración de esta máquina. */
    private val real = object : CommandRunner {
        private val runner = ProcessCommandRunner(withoutEnv = Git.HOOK_ENV)

        override fun run(command: List<String>, timeout: Duration) = runner.run(listOf("env", "GIT_CONFIG_GLOBAL=/dev/null", "GIT_CONFIG_SYSTEM=/dev/null") + command, timeout)
    }

    private fun git(dir: Path, vararg args: String) {
        val result = real.run(listOf("git", "-C", "$dir", "-c", "user.name=qa", "-c", "user.email=qa@example.com") + args, 20.seconds)
        assertTrue(result.ok, result.output)
    }

    private fun repo(name: String): Path = tmp.resolve(name).createDirectories().also {
        git(it, "init", "-q")
        git(it, "checkout", "-q", "-b", "feature/PROJ-1")
    }

    private fun read(vararg dirs: Path, home: Path = tmp.resolve("home"), problems: MutableList<String> = mutableListOf()) =
        Git.read(dirs.toList(), Regex("[A-Z]+-\\d+"), real, home) { problems += it }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `con git de verdad, la rama es la misma sin commits, con un tag que se llama igual y suelta`() {
        val app = repo("app")
        assertEquals("app · feature/PROJ-1 · sin commits", read(app)!!.label)

        git(app, "commit", "-q", "--allow-empty", "--no-gpg-sign", "-m", "inicio")
        git(app, "tag", "feature/PROJ-1")
        val info = read(app)!!
        assertEquals("feature/PROJ-1", info.branch, "no heads/feature/PROJ-1")
        assertEquals("PROJ-1", info.ticket)
        assertEquals(false, info.dirty)

        app.resolve("nuevo.txt").writeText("x")
        assertEquals(true, read(app)!!.dirty)

        git(app, "checkout", "-q", "--detach")
        assertNull(read(app)!!.branch)
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `si toda la carpeta personal es un repo, un APK en Descargas no toma su rama`() {
        val home = repo("casa")
        val suite = repo("suite")

        assertEquals("suite", read(home.resolve("Downloads").createDirectories(), suite, home = home)!!.repo)
        assertEquals("casa", read(home.resolve("Downloads"))!!.repo, "si no es la carpeta personal, sí")
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `un repo que git no deja leer dice por que, y una carpeta comun no es un problema`() {
        val problems = mutableListOf<String>()
        val broken = tmp.resolve("roto").createDirectories()
        broken.resolve(".git").writeText("gitdir: /no/existe\n")

        assertNull(read(broken, problems = problems))
        assertTrue("roto/.git" in problems.single() && !problems.single().startsWith("fatal"), problems.toString())

        problems.clear()
        assertNull(read(tmp.resolve("comun").createDirectories(), problems = problems))
        assertEquals(emptyList<String>(), problems)
    }

    @Test
    fun `si git no contesta cuando se le piden los cambios, no dice que no hay`() {
        val app = tmp.resolve("app").createDirectories()
        val slow = FakeGit(mapOf(app to "a1b2c3d"), branch = "main")
        val runner = CommandRunner { command, timeout ->
            if ("status" in command) throw TestigoException("git status no terminó en 10s.") else slow.run(command, timeout)
        }

        val info = Git.read(listOf(app), null, runner)!!

        assertNull(info.dirty)
        assertEquals("app · main · a1b2c3d · no se pudo saber si hay cambios sin commit", info.label)
    }
}
