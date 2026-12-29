package testigo.android

import testigo.TestigoException
import testigo.process.CommandResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile

class AndroidToolsTest {

    @TempDir
    lateinit var tmp: Path

    @Test
    fun `lee la lista de adb devices`() {
        val output = """
            * daemon not running; starting now at tcp:5037
            * daemon started successfully
            List of devices attached
            emulator-5554          device product:sdk_gphone16k_arm64 model:sdk_gphone16k_arm64 device:emu64a16k transport_id:1
            NJ4LEYGMFQ6XJRKN       unauthorized usb:1-1 transport_id:2

        """.trimIndent()

        assertEquals(
            listOf(
                AdbDevice("emulator-5554", "device", "sdk gphone16k arm64"),
                AdbDevice("NJ4LEYGMFQ6XJRKN", "unauthorized", null),
            ),
            AdbParsers.devices(output),
        )
    }

    @Test
    fun `entiende un serial con espacios y un telefono sin permisos en Linux`() {
        val output = """
            List of devices attached
            adb-1A2B3C-xYz (2)._adb-tls-connect._tcp device product:x model:Pixel_9 device:y transport_id:3
            0123456789ABCDEF       no permissions (missing udev rules? user is in the plugdev group); see [http://developer.android.com/tools/device.html] usb:1-1
            FA7        algo_nuevo usb:1-2
        """.trimIndent()

        val devices = AdbParsers.devices(output)

        assertEquals(
            listOf(
                AdbDevice("adb-1A2B3C-xYz (2)._adb-tls-connect._tcp", "device", "Pixel 9"),
                AdbDevice("0123456789ABCDEF", "no permissions", null),
                AdbDevice("FA7", "algo_nuevo", null),
            ),
            devices,
        )
        val error = assertThrows(TestigoException::class.java) { DeviceSelector.select(devices, "0123456789ABCDEF") }
        assertTrue("reglas de udev" in error.message!!, error.message)
    }

    @Test
    fun `una app quitada solo del usuario principal cuenta como no instalada`() {
        // Capturado de un emulador con Android 15 tras `pm uninstall --user 0`, con la app también en un perfil de trabajo.
        val dumpsys = """
            Packages:
              Package [com.empresa.app] (7ca9787):
                appId=10234
                versionCode=70 minSdk=23 targetSdk=36
                lastUpdateTime=2026-10-16 12:34:56
                User 0: ceDataInode=-1 deDataInode=-1 installed=false hidden=false suspended=false stopped=true
                User 11: ceDataInode=0 deDataInode=0 installed=true hidden=false suspended=false stopped=false
        """.trimIndent()

        assertNull(AdbParsers.installedPackage(dumpsys, "com.empresa.app"))
        assertEquals(70L, AdbParsers.installedPackage(dumpsys.replace("installed=false", "installed=true"), "com.empresa.app")?.versionCode)
    }

    @Test
    fun `con otro usuario en pantalla cuenta la instalacion y el uid de ese usuario`() {
        // Capturado de un emulador con Android 15, con la app solo en el usuario principal.
        val dumpsys = """
            Packages:
              Package [com.empresa.app] (7ca9787):
                appId=10207
                User 0: ceDataInode=361086 deDataInode=57949 installed=true hidden=false stopped=false
                User 10: ceDataInode=0 deDataInode=0 installed=false hidden=false stopped=false
        """.trimIndent()

        assertNull(AdbParsers.installedPackage(dumpsys, "com.empresa.app", user = 10))
        val everywhere = dumpsys.replace("installed=false", "installed=true")
        assertEquals(1_010_207, AdbParsers.installedPackage(everywhere, "com.empresa.app", user = 10)!!.uid)
        assertEquals(10_207, AdbParsers.installedPackage(everywhere, "com.empresa.app")!!.uid)
    }

    @Test
    fun `lee el usuario que esta en pantalla, y sin respuesta es el principal`() {
        fun info(output: String) = Adb(Path.of("adb")) { _, _ -> CommandResult(0, output, "") }.deviceInfo("NJ4")

        assertEquals("NJ4 · Pixel · Android 15 (API 35) · usuario 10", info("Pixel\n15\n35\n10\n").label)
        assertEquals("NJ4 · Pixel · Android 15 (API 35)", info("Pixel\n15\n35\n0\n").label)
        assertEquals(MAIN_USER, info("Pixel\n6\n23\nError: unknown command 'get-current-user'\n").user)
    }

    @Test
    fun `los archivos de la app son los del usuario que esta en pantalla`() {
        fun files(user: String, root: Boolean = false) = AppFiles.detect("com.empresa.app") { args ->
            when (args.first()) {
                "am" -> CommandResult(0, "$user\n", "")
                "run-as" -> if (root) CommandResult(1, "", "run-as: package not debuggable") else CommandResult(0, "uid=1", "")
                else -> CommandResult(0, "0\n", "")
            }
        }.files!!

        assertEquals(listOf("run-as", "com.empresa.app", "ls"), files("0").command("ls"))
        assertEquals(listOf("run-as", "com.empresa.app", "--user", "10", "ls"), files("10").command("ls"))
        assertEquals("/data/data/com.empresa.app/databases", files("0", root = true).path("databases"))
        assertEquals("/data/user/10/com.empresa.app/databases", files("10", root = true).path("databases"))
        assertEquals(listOf("run-as", "com.empresa.app", "ls"), files("Error").command("ls"), "si no se sabe, el principal")
    }

    @Test
    fun `lee version y fecha de instalacion de dumpsys package`() {
        val dumpsys = """
            Packages:
              Package [com.empresa.app] (2f1a3b):
                userId=10234
                versionCode=70 minSdk=24 targetSdk=35
                versionName=7.0.0-qa
                firstInstallTime=2026-10-01 09:00:00
                lastUpdateTime=2026-10-16 12:34:56
              Package [com.otra.app] (9c8d7e):
                versionCode=1 minSdk=24 targetSdk=35
        """.trimIndent()

        assertEquals(
            InstalledPackage(70, "7.0.0-qa", "2026-10-16 12:34:56", uid = 10234),
            AdbParsers.installedPackage(dumpsys, "com.empresa.app"),
        )
        assertNull(AdbParsers.installedPackage("Unable to find package: com.empresa.app", "com.empresa.app"))
    }

    @Test
    fun `con un solo dispositivo listo lo elige solo`() {
        val devices = listOf(AdbDevice("emulator-5554", "device", null), AdbDevice("ABC", "offline", null))

        assertEquals("emulator-5554", DeviceSelector.select(devices, null).serial)
    }

    @Test
    fun `con varios dispositivos pide --device`() {
        val devices = listOf(AdbDevice("emulator-5554", "device", "Pixel 10"), AdbDevice("NJ4", "device", "21091116AG"))

        val error = assertThrows(TestigoException::class.java) { DeviceSelector.select(devices, null) }

        assertTrue(error.message!!.contains("--device"), error.message)
        assertTrue(error.message!!.contains("NJ4"), error.message)
        assertEquals("NJ4", DeviceSelector.select(devices, "NJ4").serial)
    }

    @Test
    fun `sin dispositivos o sin autorizar es un error claro`() {
        val none = assertThrows(TestigoException::class.java) { DeviceSelector.select(emptyList(), null) }
        val unauthorized = assertThrows(TestigoException::class.java) {
            DeviceSelector.select(listOf(AdbDevice("NJ4", "unauthorized", null)), null)
        }
        val missing = assertThrows(TestigoException::class.java) {
            DeviceSelector.select(listOf(AdbDevice("emulator-5554", "device", null)), "NJ4")
        }

        assertTrue(none.message!!.contains("No hay dispositivos"), none.message)
        assertTrue(unauthorized.message!!.contains("depuración"), unauthorized.message)
        assertTrue(missing.message!!.contains("emulator-5554"), missing.message)
    }

    private fun refused(vararg devices: AdbDevice, requested: String? = null): String =
        assertThrows(TestigoException::class.java) { DeviceSelector.select(devices.toList(), requested) }.message!!

    @Test
    fun `cada estado de adb dice que hacer`() {
        fun state(name: String, serial: String = "NJ4") = refused(AdbDevice(serial, name, null))

        assertTrue("acepta el aviso" in state("authorizing"))
        assertTrue("vuelve a conectarlo" in state("connecting"))
        assertTrue("`fastboot -s NJ4 reboot`" in state("bootloader"))
        for (mode in listOf("recovery", "rescue", "sideload")) assertTrue("está en modo $mode" in state(mode) && "`adb -s NJ4 reboot`" in state(mode))
        assertTrue("`adb -s 'adb-1A (2)._adb-tls-connect._tcp' attach`" in state("detached", "adb-1A (2)._adb-tls-connect._tcp"))
        assertTrue("estado: raro" in state("raro"))
    }

    @Test
    fun `si ninguno esta listo los nombra a todos, cada uno con lo que le falta`() {
        val message = refused(AdbDevice("NJ4", "unauthorized", null), AdbDevice("FA7", "recovery", null))

        assertEquals(3, message.lines().size, message)
        assertTrue("NJ4 no autorizó la depuración" in message && "FA7 está en modo recovery" in message, message)
    }

    @Test
    fun `espera unos segundos a un dispositivo que se esta conectando`() {
        var waited = 0
        fun await(vararg states: String): AdbDevice {
            var reads = 0
            waited = 0
            return DeviceSelector.await({ listOf(AdbDevice("NJ4", states[reads++.coerceAtMost(states.lastIndex)], null)) }, null) { waited++ }
        }

        assertEquals("device", await("authorizing", "offline", "device").state)
        assertEquals(2, waited)
        assertThrows(TestigoException::class.java) { await("connecting") }
        assertEquals(5, waited, "con un límite")
        assertThrows(TestigoException::class.java) { await("unauthorized") }
        assertEquals(0, waited, "sin esperar lo que depende de la persona")
    }

    @Test
    fun `si el servidor de adb se cuelga dice como reiniciarlo`() {
        fun devices(run: () -> CommandResult) =
            assertThrows(TestigoException::class.java) { Adb(Path.of("adb")) { _, _ -> run() }.devices() }.message!!

        assertTrue("adb kill-server" in devices { throw TestigoException("adb devices no terminó en 30s.") })
        assertTrue("adb kill-server" in devices { CommandResult(1, "", "adb: failed to check server version: cannot connect to daemon") })
        assertEquals("No se pudo ejecutar adb: error=13", devices { throw TestigoException("No se pudo ejecutar adb: error=13") })
    }

    @Test
    fun `usa el aapt2 de los build-tools mas nuevos`() {
        val buildTools = tmp.resolve("sdk/build-tools")
        listOf("9.0.0", "35.0.0", "36.1.0", "36.0.0").forEach {
            buildTools.resolve(it).createDirectories().resolve("aapt2").createFile()
        }
        buildTools.resolve("37.0.0-rc1").createDirectories()

        assertEquals(buildTools.resolve("36.1.0/aapt2"), AndroidSdk.latestAapt2(buildTools))
    }

    @Test
    fun `encuentra adb en ANDROID_HOME`() {
        val sdk = tmp.resolve("sdk")
        sdk.resolve("platform-tools").createDirectories().resolve("adb").createFile()

        val located = AndroidSdk.locate(env = mapOf("ANDROID_HOME" to sdk.toString()), home = tmp, osName = "Mac OS X")

        assertEquals(sdk.resolve("platform-tools/adb"), located.adb)
    }

    @Test
    fun `sin ANDROID_HOME usa la ruta por defecto de Android Studio`() {
        val sdk = tmp.resolve("Library/Android/sdk")
        sdk.resolve("platform-tools").createDirectories().resolve("adb").createFile()
        sdk.resolve("build-tools/36.1.0").createDirectories().resolve("aapt2").createFile()

        val located = AndroidSdk.locate(env = emptyMap(), home = tmp, osName = "Mac OS X")

        assertEquals(sdk.resolve("platform-tools/adb"), located.adb)
        assertEquals(sdk.resolve("build-tools/36.1.0/aapt2"), located.aapt2)
    }

    @Test
    fun `sin build-tools usa el aapt2 del PATH, y en Linux ARM el PATH va primero`() {
        val sdk = tmp.resolve("sdk")
        listOf("platform-tools/adb", "build-tools/36.0.0/aapt2").forEach { sdk.resolve(it).also { file -> file.parent.createDirectories() }.createFile() }
        val bin = tmp.resolve("usr/bin").createDirectories()
        listOf("adb", "aapt2").forEach { bin.resolve(it).createFile() }
        val env = mapOf("ANDROID_HOME" to sdk.toString(), "PATH" to bin.toString())

        assertEquals(AndroidSdk(sdk.resolve("platform-tools/adb"), sdk.resolve("build-tools/36.0.0/aapt2")), AndroidSdk.locate(env, tmp, "Linux", "amd64"))
        // Google solo publica esas herramientas para Linux x86-64: las del SDK no corren ahí.
        assertEquals(AndroidSdk(bin.resolve("adb"), bin.resolve("aapt2")), AndroidSdk.locate(env, tmp, "Linux", "aarch64"))
        assertEquals(bin.resolve("aapt2"), AndroidSdk.locate(env - "ANDROID_HOME", tmp, "Linux", "amd64").aapt2)
    }

    @Test
    fun `sin SDK ni adb en el PATH termina con un error claro`() {
        val error = assertThrows(TestigoException::class.java) {
            AndroidSdk.locate(env = mapOf("PATH" to tmp.toString()), home = tmp, osName = "Linux")
        }

        assertTrue(error.message!!.contains("ANDROID_HOME"), error.message)
    }
}
