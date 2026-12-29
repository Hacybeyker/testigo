package testigo.preflight

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import testigo.ExitCode
import testigo.TestigoException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories

class EvidencePlaceTest {

    @TempDir
    lateinit var tmp: Path

    private val mega = 1024L * 1024

    private fun place(out: Path, free: Map<String, Long?> = emptyMap(), home: Path = tmp) =
        EvidencePlace(out, tmp.resolve("tmp").createDirectories(), home) { folder -> free.getOrDefault(folder.fileName.toString(), 10_000 * mega) }

    @Test
    fun `sin espacio en la carpeta temporal no corre, aunque la evidencia vaya a otro disco`() {
        val out = tmp.resolve("evidence").createDirectories()
        val place = place(out, mapOf("tmp" to 49 * mega))

        val problem = assertThrows(TestigoException::class.java) { place.check() }
        assertEquals(ExitCode.ENVIRONMENT, problem.exitCode)
        assertEquals("Quedan 49 MB libres en el disco de la carpeta temporal (${tmp.resolve("tmp")}). Libera espacio y vuelve a correr.", problem.message)
    }

    @Test
    fun `con poco espacio avisa y corre, y si no se sabe cuanto hay no dice nada`() {
        val out = tmp.resolve("evidence").createDirectories()

        val low = place(out, mapOf("evidence" to 499 * mega))
        assertNull(low.problem())
        assertEquals(listOf("Quedan 499 MB libres en el disco de la evidencia ($out): puede no alcanzar, sobre todo con video."), low.warnings())

        assertEquals(emptyList<String>(), place(out, mapOf("evidence" to 500 * mega)).warnings())
        assertEquals(emptyList<String>(), place(out, mapOf("evidence" to null, "tmp" to null)).also { it.check() }.warnings())
    }

    @Test
    fun `mide el disco aunque la carpeta de la evidencia todavia no exista`() {
        val place = place(tmp.resolve("nueva/evidence"), mapOf(tmp.fileName.toString() to 10 * mega))

        assertTrue(place.problem()!!.startsWith("Quedan 10 MB libres"), place.problem())
    }

    @Test
    fun `avisa si la evidencia cae en una carpeta que se sincroniza, sin decir de quien es la cuenta`() {
        val folders = mapOf(
            "Library/Mobile Documents/com~apple~CloudDocs/evidence" to "iCloud",
            "Library/CloudStorage/GoogleDrive-qa@example.com/Mi unidad/evidence" to "Google Drive",
            "Library/CloudStorage/OneDrive-Empresa/evidence" to "OneDrive",
            "Library/CloudStorage/Box-Box/evidence" to "Box",
            "Dropbox/evidence" to "Dropbox",
            "OneDrive - Empresa/evidence" to "OneDrive",
        )
        for ((folder, service) in folders) {
            val warning = place(tmp.resolve(folder)).warnings().single()
            assertTrue("una carpeta que $service sube a internet" in warning, "$folder: $warning")
            assertTrue("example.com" !in warning && "Empresa" !in warning, warning)
        }
        for (folder in listOf("app/evidence", "app/Dropbox/evidence", "Library/Caches/evidence")) {
            assertEquals(emptyList<String>(), place(tmp.resolve(folder)).warnings(), folder)
        }
        assertEquals(emptyList<String>(), place(tmp.resolve("Dropbox/evidence"), home = tmp.resolve("otra")).warnings())
    }

    @Test
    fun `tambien si se llega a esa carpeta por un enlace`() {
        val drive = tmp.resolve("Library/CloudStorage/Dropbox/evidence").createDirectories()
        val link = Files.createSymbolicLink(tmp.resolve("evidence"), drive)

        assertTrue("Dropbox" in place(link).warnings().single())
    }
}
