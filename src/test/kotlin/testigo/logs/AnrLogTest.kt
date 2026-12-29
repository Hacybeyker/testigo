package testigo.logs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AnrLogTest {

    /** `logcat -b system -d -v threadtime -s ActivityManager:E`, capturado de un emulador con Android 15 y recortado. */
    private val real = """
        --------- beginning of system
        12-29 10:51:39.079   566  8606 E ActivityManager: ANR in com.empresa.app (com.empresa.app/.Main)
        12-29 10:51:39.079   566  8606 E ActivityManager: PID: 8557
        12-29 10:51:39.079   566  8606 E ActivityManager: Reason: Input dispatching timed out (b927078 com.empresa.app/com.empresa.app.Main (server) is not responding. Waited 5005ms for MotionEvent(deviceId=-1, eventTime=361162000000, source=TOUCHSCREEN, pointers=[0: (540.0, 433.0)]), policyFlags=0x6b000000).
        12-29 10:51:39.079   566  8606 E ActivityManager: Parent: com.empresa.app/.Main
        12-29 10:51:39.079   566  8606 E ActivityManager: Load: 40.72 / 12.52 / 4.38
        12-29 10:51:39.079   566  8606 E ActivityManager:
        12-29 10:51:39.079   566  8606 E ActivityManager: CPU usage from 82132ms to -5ms ago (2026-12-29 10:50:16.518 to 2026-12-29 10:51:38.655):
        12-29 10:51:39.079   566  8606 E ActivityManager:   48% 8557/com.empresa.app: 17% user + 30% kernel / faults: 1263 minor 51 major
        12-29 10:51:39.079   566  8606 E ActivityManager:   29% 4417/com.otra.app: 8.5% user + 21% kernel / faults: 1819 minor 56 major
        12-29 10:51:39.079   566  8606 E ActivityManager:     8.5% 4422/Jit thread pool: 0% user + 8.5% kernel
        12-29 10:51:39.079   566  8606 E ActivityManager:    +0% 7337/highpool[7]: 0% user + 0% kernel
        12-29 10:51:39.079   566  8606 E ActivityManager: 94% TOTAL: 31% user + 37% kernel + 4.1% iowait
        12-29 10:51:40.000   566   901 E ActivityManager: Service crashed 3 times: com.otra.app/.Sync
    """.trimIndent()

    @Test
    fun `toma el ANR de la app con lo que gastaba el dispositivo, sin nombrar a las otras apps`() {
        val anr = AnrLog.extract(real, "com.empresa.app")!!

        assertEquals(
            "Input dispatching timed out (b927078 com.empresa.app/com.empresa.app.Main (server) is not responding. Waited 5005ms for MotionEvent)",
            AnrLog.summary(anr),
        )
        assertTrue("Load: 40.72" in anr && "8557/com.empresa.app" in anr && "94% TOTAL" in anr, anr)
        assertFalse("com.otra.app" in anr || "Jit thread" in anr || "highpool" in anr, anr)
    }

    @Test
    fun `el ANR de otra app no es de la nuestra`() {
        assertNull(AnrLog.extract(real, "com.otra.app"))
        assertNull(AnrLog.extract(real, "com.empresa"), "no basta con que el nombre empiece igual")
        assertNull(AnrLog.extract("", "com.empresa.app"))
    }

    @Test
    fun `reconoce un proceso de la app con otro nombre por el componente que no respondio`() {
        fun anr(process: String) = listOf("ANR in $process", "PID: 900", "Reason: executing service com.empresa.app/.Sync")
            .joinToString("\n") { "12-29 10:51:39.079   566  8606 E ActivityManager: $it" }

        assertEquals("executing service com.empresa.app/.Sync", AnrLog.summary(AnrLog.extract(anr("com.otro.nombre"), "com.empresa.app")!!))
        assertEquals(3, AnrLog.extract(anr("com.empresa.app:push"), "com.empresa.app")!!.lines().size)
    }
}
