package testigo

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.PrintHelpMessage
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.core.subcommands
import testigo.cli.DoctorCommand
import testigo.cli.TestigoCommand
import testigo.cli.InitCommand
import testigo.cli.ListCommand
import testigo.cli.RunCommand
import testigo.cli.SetupCommand
import testigo.process.Cleanup
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    // En el orden en que se usan: preparar la máquina, crear la suite, revisar, ver los flows y ejecutar.
    val command = TestigoCommand().subcommands(SetupCommand(), InitCommand(), DoctorCommand(), ListCommand(), RunCommand())
    val code = execute(command, args)
    if (code != ExitCode.OK.code) exitProcess(code)
}

/** Lo mismo que hace `main()` de Clikt, salvo los códigos de salida (ver [exitCode]) y los errores fuera de Clikt. */
internal fun execute(command: CliktCommand, args: Array<String>): Int = try {
    command.parse(args)
    ExitCode.OK.code
} catch (e: CliktError) {
    command.echoFormattedHelp(e)
    exitCode(e)
} catch (e: TestigoException) {
    Cleanup.settle()
    // Un problema esperado (adb que no responde, un archivo que falta) en medio de un comando: sin stacktrace.
    System.err.println("Error: ${e.message}")
    e.exitCode.code
} catch (e: Throwable) {
    // Con Ctrl+C, lo que falla es por el cierre: no es un error que mostrar, y el código es el de la señal.
    Cleanup.settle()
    // También los Error (sin memoria, una librería nativa que no carga): la JVM saldría con 1, que es «un flow falló».
    System.err.println("Error inesperado del runner (no es un fallo de tus flows): $e")
    e.printStackTrace()
    ExitCode.ENVIRONMENT.code
}

/**
 * Clikt termina con 1 ante un flag mal escrito, pero en el runner 1 significa "un flow falló". Un error de uso
 * (o `testigo` sin comando) es un error de configuración: 2. El resto (`--help`, `--version`, [com.github.ajalt.clikt.core.ProgramResult])
 * conserva su código.
 */
internal fun exitCode(e: CliktError): Int = when {
    e is UsageError -> ExitCode.ENVIRONMENT.code
    e is PrintHelpMessage && e.error -> ExitCode.ENVIRONMENT.code
    else -> e.statusCode
}
