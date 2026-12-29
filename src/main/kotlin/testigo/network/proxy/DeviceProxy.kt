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
    private var before: String? = null

    /** El puerto del dispositivo que llega hasta el proxy, o null. */
    @Volatile
    var port: Int? = null
        private set

    /** adb dejó de contestar durante el flow: el dispositivo quitó el proxy solo, y desde ahí la app salió sin pasar por él. */
    val lost: Boolean get() = watcher?.isAlive == false && !Cleanup.closing

    /** [authority]: con adbd como root, se le suma a las del sistema mientras dure el flow, y ninguna app tiene que cambiar. */
    fun start(port: Int, authority: CertificateAuthority?) {
        before = current()
        val devicePort = reverse(port)
        this.port = devicePort
        Cleanup.register(this) { unreverse(devicePort) }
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
            val denied = lines.firstOrNull { "Exception" in it }
            val hint = denied?.let { ": $it. En un Xiaomi, activa «Depuración USB (ajustes de seguridad)» en las opciones de desarrollador" }.orEmpty()
            throw TestigoException("no se pudo poner el proxy en el dispositivo: ${(lines.lastOrNull() ?: "adb se cerró") + hint}")
        }
    }

    /** Devuelve el dispositivo a como estaba. null si quedó bien; si no, qué hacer. */
    fun stop(): String? {
        watcher?.let {
            close(it)
            Cleanup.unregister(it)
        }
        watcher = null
        port?.let(::unreverse)
        port = null
        Cleanup.unregister(this)
        if (restored()) return null
        // Sin el script (un Android viejo no le avisa que su entrada se cerró), desde aquí.
        runCatching { runner.run(adb("shell", restore(before)), 15.seconds) }
        if (restored()) return null
        return "no se pudo comprobar que el proxy del dispositivo quedó como estaba: si se queda sin internet, ejecuta " +
            "adb -s ${shellQuote(serial)} shell settings put global http_proxy ${before ?: ":0"}"
    }

    private fun restored(): Boolean = try {
        current() == before
    } catch (_: TestigoException) {
        false // adb no contesta: no se sabe
    }

    private fun unreverse(port: Int) {
        runCatching { runner.run(adb("reverse", "--remove", "tcp:$port"), 10.seconds) }
    }

    private fun close(process: Process) {
        runCatching { process.outputStream.close() }
        if (!process.waitFor(STOP_S, TimeUnit.SECONDS)) process.destroyForcibly()
    }

    /**
     * El proxy que ya tenía, por ejemplo el de Charles; null si ninguno.
     * @throws TestigoException si adb no contesta, o si lo puso un administrador del dispositivo: ese no se sabe devolver igual.
     */
    private fun current(): String? {
        val result = runner.run(adb("shell", CURRENT), 10.seconds)
        if (!result.ok) throw TestigoException("no se pudo leer el proxy que tiene el dispositivo: ${result.reason}")
        val (own, host, script) = (result.stdout.lines().map { it.trim() } + listOf("", "", "")).take(3)
        if (ADDRESS.matches(own)) return own
        val other = listOf(host, script).firstOrNull { it.isNotEmpty() && it != "null" } ?: return null
        throw TestigoException("el dispositivo ya usa otro proxy ($other), puesto por un administrador o por una app, y testigo no lo cambia")
    }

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

        /** `:0` deja vacío el nombre del segundo. */
        internal const val CURRENT = "for k in http_proxy global_http_proxy_host global_proxy_pac_url; do settings get global \$k; done"
        private const val SYSTEM = "/system/etc/security/cacerts"

        /** Desde Android 14 las autoridades vienen en un módulo que cada app ve por su cuenta, desde zygote. */
        private const val MODULE = "/apex/com.android.conscrypt/cacerts"

        internal fun script(address: String, before: String?, authority: CertificateAuthority?): String = buildString {
            append("trap '' HUP PIPE INT TERM\n")
            if (authority != null) append(trust(authority))
            append("settings put global http_proxy $address\n")
            // Se mira el ajuste y no el código de salida: si no hay permiso, unos Android dicen que salió bien.
            append("[ \"$(settings get global http_proxy)\" = $address ] || { ${if (authority != null) UNTRUST.trim().replace("\n", "; ") + "; " else ""}echo 'el dispositivo no dejó cambiar su proxy'; exit 1; }\n")
            append("echo $READY\n")
            append("cat >/dev/null\n")
            append(restore(before)).append('\n')
            if (authority != null) append(UNTRUST)
        }

        /**
         * `:0` es lo que hace que Android lo suelte en el momento; borrar la clave, solo al reiniciar. Lo hace un instante después
         * de que cambia: si para entonces la clave ya no está, se queda con el proxy de antes. Por eso se espera a que lo suelte.
         */
        internal fun restore(before: String?): String =
            if (before != null) {
                "settings put global http_proxy '$before'"
            } else {
                "settings put global http_proxy :0; n=0; while [ \$n -lt 10 ]; do h=\$(settings get global global_http_proxy_host); " +
                    "case \"\$h\" in ''|null) break ;; esac; sleep 0.1; n=\$((n+1)); done; for k in http_proxy global_http_proxy_host global_http_proxy_port global_http_proxy_exclusion_list; " +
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
