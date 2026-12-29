package testigo.artifact

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.name
import kotlin.io.path.setLastModifiedTime
import kotlin.io.path.writeText

class ApkCacheTest {

    @TempDir
    lateinit var tmp: Path

    private fun file(name: String, hoursAgo: Int, bytes: Int = 10): Path = tmp.resolve(name).also {
        it.writeText("x".repeat(bytes))
        it.setLastModifiedTime(FileTime.fromMillis(System.currentTimeMillis() - hoursAgo * 3_600_000L))
    }

    private val left get() = ApkCache(tmp).files().map { it.name }.sorted()

    @Test
    fun `al pasar el limite borra los que hace mas que no se usan`() {
        file("a.apks", hoursAgo = 50)
        file("b.apks", hoursAgo = 40)
        file("c.apks", hoursAgo = 30)
        file("a-medias.1.tmp.apks", hoursAgo = 60)
        val cache = ApkCache(tmp, limit = 20)
        assertEquals(30, cache.size(), "sin contar lo que se está generando")

        cache.used(tmp.resolve("a.apks"))
        cache.trim()

        assertEquals(listOf("a.apks", "c.apks"), left)
    }

    @Test
    fun `no toca nada bajo el limite ni lo que se uso en la ultima hora`() {
        file("a.apks", hoursAgo = 50)
        ApkCache(tmp, limit = 10).trim()
        assertEquals(listOf("a.apks"), left)

        file("b.apks", hoursAgo = 0)
        ApkCache(tmp, limit = 1).trim()
        assertEquals(listOf("b.apks"), left, "otra corrida puede estar instalándolo")
    }

    @Test
    fun `sin carpeta no hay nada que contar`() {
        assertEquals(0, ApkCache(tmp.resolve("no-existe")).size())
    }
}
