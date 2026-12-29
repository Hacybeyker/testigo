package testigo

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.PrintHelpMessage
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.UsageError
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MainTest {

    @Test
    fun `un flag mal escrito o testigo sin comando terminan con 2, no con el 1 de un flow fallido`() {
        assertEquals(2, exitCode(UsageError("no such option --recrod")))
        assertEquals(2, exitCode(PrintHelpMessage(null, error = true)))
    }

    @Test
    fun `un fallo de la JVM termina con 2, no con el 1 de un flow fallido`() {
        fun failing(problem: Throwable) = object : CliktCommand(name = "testigo") {
            override fun run() = throw problem
        }

        // Lo que lanza una librería nativa que no carga: es un Error, no una Exception.
        assertEquals(2, execute(failing(UnsatisfiedLinkError("sqlitejdbc")), emptyArray()))
        assertEquals(2, execute(failing(IllegalStateException("x")), emptyArray()))
        assertEquals(3, execute(failing(TestigoException("x", ExitCode.POLICY)), emptyArray()))
        assertEquals(1, execute(failing(ProgramResult(1)), emptyArray()))
    }

    @Test
    fun `help, version y los codigos del runner se conservan`() {
        assertEquals(0, exitCode(PrintHelpMessage(null)))
        assertEquals(0, exitCode(PrintMessage("testigo version ${BuildInfo.VERSION}")))
        assertEquals(4, exitCode(ProgramResult(4)))
        assertEquals(130, exitCode(ProgramResult(130)))
    }
}
