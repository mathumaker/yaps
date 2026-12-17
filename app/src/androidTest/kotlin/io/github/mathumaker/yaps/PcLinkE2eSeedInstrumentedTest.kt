package io.github.mathumaker.yaps

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.model.CaptureOrigin
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Seeds the emulator for the PC Link end-to-end test (desktop `EmulatorEndToEndTest`):
 * picks the default local master folder and creates a fresh 3-page scan named [SCAN_NAME],
 * deleting older E2E scans first. Run it, then run the desktop test against the same emulator.
 */
@RunWith(AndroidJUnit4::class)
class PcLinkE2eSeedInstrumentedTest {

    @Test
    fun seedPcLinkScan() {
        val cacheDir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        var seededId: String? = null
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { act ->
                runBlocking {
                    val repo = act.projectRepository
                    if (!repo.isMasterFolderAccessible()) repo.selectDefaultLocalMasterFolder()
                    repo.listProjects()
                        .filter { it.name.startsWith(SCAN_NAME) }
                        .forEach { repo.deleteProject(it.projectId) }
                    val project = repo.createProject(SCAN_NAME)
                    repeat(3) { i ->
                        val jpg = File(cacheDir, "pc_link_seed_$i.jpg")
                        writePageJpeg(jpg, i)
                        repo.addSourceFile(project.projectId, jpg, "jpg", CaptureOrigin.CAMERA, 0, 0)
                        jpg.delete()
                    }
                    seededId = project.projectId
                    assertThat(repo.loadManifest(project.projectId)!!.activePages()).hasSize(3)
                    assertThat(repo.listLinkProjects().map { it.projectId }).contains(project.projectId)
                }
            }
        }
        assertThat(seededId).isNotNull()
    }

    private fun writePageJpeg(file: File, index: Int) {
        val bmp = Bitmap.createBitmap(900, 1200, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(60, 60, 60))
        val paper = Paint().apply { color = Color.rgb(245, 243, 238) }
        canvas.drawRect(90f, 110f, 810f, 1090f, paper)
        val ink = Paint().apply { color = Color.BLACK; textSize = 40f; isAntiAlias = true }
        for (line in 0 until 18) {
            canvas.drawText("PC Link page ${index + 1} line ${line + 1}", 130f, 190f + line * 48f, ink)
        }
        file.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bmp.recycle()
    }

    companion object {
        const val SCAN_NAME = "PC Link E2E"
    }
}
