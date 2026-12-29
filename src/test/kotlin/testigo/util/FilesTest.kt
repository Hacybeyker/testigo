package testigo.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Path

class FilesTest {

    @Test
    fun `un disco lleno se dice en español, venga de donde venga, con el archivo desde la carpeta de la corrida`() {
        val root = Path.of("/evidencia/20261016-143012")

        assertEquals("no queda espacio en el disco (login/logcat.txt)", FileSystemException("$root/login/logcat.txt", null, "No space left on device").detail(root))
        assertEquals("no queda espacio en el disco", IOException("No space left on device").detail(root))
        assertEquals("no tienes permiso (revisa los permisos o si es de solo lectura) (/otra/a.txt)", AccessDeniedException("/otra/a.txt").detail(root))
    }
}
