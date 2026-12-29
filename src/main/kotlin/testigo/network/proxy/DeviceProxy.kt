package testigo.network.proxy

import testigo.TestigoException
import testigo.process.Cleanup
import testigo.process.CommandRunner
import testigo.util.shellQuote
import java.io.BufferedReader
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.Duration.Companion.seconds

/**
 * Manda el tráfico HTTP del dispositivo al proxy de esta máquina mientras dura un flow, por el cable o el emulador
 * (`adb reverse`), sin tocar el Wi-Fi.
 *
 * Quien lo cambia y lo devuelve es un mismo script que corre **en el dispositivo** y espera a que se cierre su entrada. Así
 * queda como estaba también si testigo muere con `kill -9` o se desconecta el cable: un teléfono con un proxy que ya no
 * existe se queda sin internet.
 */
internal class DeviceProxy(
    private val adb: Path,
    private val serial: String,
    private val runner: CommandRunner,
    private val open: (List<String>) -> Process = { ProcessBuilder(it).redirectErrorStream(true).start() },
) {
    private var watcher: Process? = null
    private var reversed: Int? = null
    private var before: String? = null

    /** [authority]: con adbd como root, se le suma a las del sistema mientras dure el flow, y ninguna app tiene que cambiar. */
    fun start(port: Int, authority: CertificateAuthority?) {
        before = current()
        val devicePort = reverse(port)
        reversed = devicePort
        val command = adb("shell", script("127.0.0.1:$devicePort", before, authority))
        val process = Cleanup.start({ open(command) }) { close(it) }
        watcher = process
        val answer = CompletableFuture.supplyAsync { firstLines(process.inputStream.bufferedReader()) }
        val lines = try {
            answer.get(START_S, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            listOf("no contestó en $START_S s")
        }
        if (lines.lastOrNull() != READY) {
            stop()
            throw TestigoException("no se pudo poner el proxy en el dispositivo: ${lines.lastOrNull() ?: "adb se cerró"}")
        }
    }

    /** Devuelve el dispositivo a como estaba. null si quedó bien; si no, qué hacer. */
    fun stop(): String? {
        watcher?.let {
            close(it)
            Cleanup.unregister(it)
        }
        watcher = null
        reversed?.let { runCatching { runner.run(adb("reverse", "--remove", "tcp:$it"), 10.seconds) } }
        reversed = null
        if (runCatching { current() }.getOrDefault(before) == before) return null
        // Sin el script (un Android viejo no le avisa que su entrada se cerró), desde aquí.
        runCatching { runner.run(adb("shell", restore(before)), 15.seconds) }
        if (runCatching { current() }.getOrNull() == before) return null
        return "el proxy del dispositivo no se pudo quitar: ejecuta adb -s ${shellQuote(serial)} shell settings put global http_proxy :0"
    }

    private fun close(process: Process) {
        runCatching { process.outputStream.close() }
        if (!process.waitFor(STOP_S, TimeUnit.SECONDS)) process.destroyForcibly()
    }

    /** El proxy que ya tenía, por ejemplo el de Charles; null si ninguno. */
    private fun current(): String? =
        runner.run(adb("shell", "settings", "get", "global", "http_proxy"), 10.seconds).stdout.trim().takeIf { ADDRESS.matches(it) }

    private fun reverse(port: Int): Int {
        val free = runner.run(adb("reverse", "tcp:0", "tcp:$port"), 10.seconds)
        free.stdout.trim().toIntOrNull()?.takeIf { free.ok }?.let { return it }
        // Un adb viejo no elige el puerto.
        val same = runner.run(adb("reverse", "tcp:$port", "tcp:$port"), 10.seconds)
        if (!same.ok) throw TestigoException("adb reverse falló: ${same.reason}")
        return port
    }

    private fun firstLines(output: BufferedReader): List<String> = buildList {
        while (true) {
            val line = output.readLine()?.trim() ?: return@buildList
            if (line.isNotEmpty()) add(line)
            if (line == READY) return@buildList
        }
    }

    private fun adb(vararg args: String) = listOf(adb.toString(), "-s", serial) + args

    companion object {
        const val READY = "testigo-listo"
        private const val START_S = 20L
        private const val STOP_S = 8L
        private val ADDRESS = Regex("""[\w.:\[\]-]+:[1-9]\d*""")
        private const val SYSTEM = "/system/etc/security/cacerts"

        /** Desde Android 14 las autoridades vienen en un módulo que cada app ve por su cuenta, desde zygote. */
        private const val MODULE = "/apex/com.android.conscrypt/cacerts"

        internal fun script(address: String, before: String?, authority: CertificateAuthority?): String = buildString {
            append("trap '' HUP PIPE INT TERM\n")
            if (authority != null) append(trust(authority))
            append("settings put global http_proxy $address && echo $READY\n")
            append("cat >/dev/null\n")
            append(restore(before)).append('\n')
            if (authority != null) append(UNTRUST)
        }

        /** `:0` es lo que hace que Android lo suelte en el momento; borrar la clave, solo al reiniciar. */
        internal fun restore(before: String?): String =
            if (before != null) {
                "settings put global http_proxy '$before'"
            } else {
                "settings put global http_proxy :0; for k in http_proxy global_http_proxy_host global_http_proxy_port global_http_proxy_exclusion_list; " +
                    "do settings delete global \$k; done >/dev/null 2>&1"
            }

        /**
         * Tapa la carpeta de autoridades con una copia en memoria que suma la de testigo. No escribe en el sistema: al quitarla,
         * o al reiniciar, queda la original.
         */
        private fun trust(authority: CertificateAuthority): String = """
            |[ -d $MODULE ] && from=$MODULE || from=$SYSTEM
            |copy=$(mktemp -d /data/local/tmp/testigo-ca.XXXXXX) && cp ${'$'}from/* ${'$'}copy/ || { echo "no se pudieron leer las autoridades del sistema"; exit 1; }
            |mount -t tmpfs tmpfs $SYSTEM || { rm -rf ${'$'}copy; echo "no se pudo montar $SYSTEM"; exit 1; }
            |cp ${'$'}copy/* $SYSTEM/; rm -rf ${'$'}copy
            |n=0; while [ -e $SYSTEM/${authority.androidName}.${'$'}n ]; do n=$((n+1)); done
            |echo '${authority.pem.trimEnd()}' > $SYSTEM/${authority.androidName}.${'$'}n
            |chmod 755 $SYSTEM; chmod 644 $SYSTEM/*; chcon u:object_r:system_file:s0 $SYSTEM $SYSTEM/*
            |if [ -d $MODULE ]; then for p in $(pidof zygote64 zygote); do nsenter --mount=/proc/${'$'}p/ns/mnt -- /system/bin/mount --bind $SYSTEM $MODULE; done; fi
            |
        """.trimMargin()

        private val UNTRUST = """
            |if [ -d $MODULE ]; then for p in $(pidof zygote64 zygote); do nsenter --mount=/proc/${'$'}p/ns/mnt -- /system/bin/umount $MODULE; done; fi
            |umount $SYSTEM
            |
        """.trimMargin()
    }
}
