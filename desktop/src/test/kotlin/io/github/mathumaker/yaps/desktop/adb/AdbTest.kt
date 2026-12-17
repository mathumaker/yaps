package io.github.mathumaker.yaps.desktop.adb

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.io.IOException

class AdbTest {
    private class FakeRunner(val reply: (List<String>) -> ProcessResult) : ProcessRunner {
        val calls = mutableListOf<List<String>>()
        override fun run(command: List<String>, timeoutMs: Long): ProcessResult {
            calls += command
            return reply(command)
        }
    }

    @Test
    fun parseDevices_readsStatesAndModels_skipsDaemonChatter() {
        val out = """
            * daemon not running; starting now at tcp:5037
            * daemon started successfully
            List of devices attached
            TESTSERIAL01           device usb:1-1 product:sample_phone model:Sample_Phone device:sample transport_id:3
            emulator-5554          device product:sdk_gphone_x86 model:Android_SDK_built_for_x86 transport_id:1
            R58M12345              unauthorized usb:1-2 transport_id:4

        """.trimIndent()
        val devices = Adb.parseDevices(out)
        assertThat(devices.map { it.serial }).containsExactly("TESTSERIAL01", "emulator-5554", "R58M12345").inOrder()
        assertThat(devices[0].label).isEqualTo("Sample Phone")
        assertThat(devices[0].isReady).isTrue()
        assertThat(devices[1].isEmulator).isTrue()
        assertThat(devices[2].isReady).isFalse()
        assertThat(devices[2].hint).contains("Allow")
        assertThat(devices[2].label).isEqualTo("R58M12345")
    }

    @Test
    fun parseForwardPort_takesLastNumericLine() {
        assertThat(Adb.parseForwardPort("51234\n")).isEqualTo(51234)
        assertThat(Adb.parseForwardPort("")).isNull()
        assertThat(Adb.parseForwardPort("error: closed")).isNull()
        assertThat(Adb.parseForwardPort("99999")).isNull()
    }

    @Test
    fun forwardLink_targetsTheYapsAbstractSocket() {
        val runner = FakeRunner { ProcessResult(0, "40001\n", "") }
        val port = Adb("adb", runner).forwardLink("SER")
        assertThat(port).isEqualTo(40001)
        assertThat(runner.calls.single())
            .containsExactly("adb", "-s", "SER", "forward", "tcp:0", "localabstract:yaps-link").inOrder()
    }

    @Test
    fun transfer_failure_isAnIOExceptionWithAdbsMessage() {
        val runner = FakeRunner { ProcessResult(1, "", "adb: error: failed to get feature set: device 'SER' not found\n") }
        val t = AdbDeviceTransfer(Adb("adb", runner), "SER")
        val e = assertThrows(IOException::class.java) { t.pull("/storage/X/Scans/Book/project.json", File("x")) }
        assertThat(e.message).contains("not found")
        assertThrows(IOException::class.java) { t.push(File("x"), "/storage/X/Scans/Book/.yaps_incoming/t/files/a") }
        assertThat(runner.calls.last()).containsAtLeast("-s", "SER", "push").inOrder()
    }

    @Test
    fun transfer_passesPathsWithSpacesAsSingleArguments() {
        val runner = FakeRunner { ProcessResult(0, "1 file pulled", "") }
        AdbDeviceTransfer(Adb("adb", runner), "SER").pull("/sdcard/YAPS/My Book/source/img 1.jpg", File("out dir/img 1.jpg"))
        assertThat(runner.calls.single()).contains("/sdcard/YAPS/My Book/source/img 1.jpg")
    }

    @Test
    fun locate_prefersExplicitThenSdkThenPath() {
        val exe = if (File.separatorChar == '\\') "adb.exe" else "adb"
        val present = setOf(
            File("C:/sdk/platform-tools/$exe"),
            File("C:/onpath/$exe"),
            File("C:/custom/adb.exe"),
        )
        val env = mapOf("ANDROID_HOME" to "C:/sdk", "PATH" to "C:/nothing${File.pathSeparator}C:/onpath")
        assertThat(Adb.locate(env, appDir = null) { it in present }).isEqualTo(File("C:/sdk/platform-tools/$exe"))
        assertThat(Adb.locate(env + ("YAPS_ADB" to "C:/custom/adb.exe"), appDir = null) { it in present })
            .isEqualTo(File("C:/custom/adb.exe"))
        assertThat(Adb.locate(mapOf("PATH" to "C:/onpath"), appDir = null) { it in present }).isEqualTo(File("C:/onpath/$exe"))
        assertThat(Adb.locate(emptyMap(), appDir = null) { false }).isNull()
    }
}
