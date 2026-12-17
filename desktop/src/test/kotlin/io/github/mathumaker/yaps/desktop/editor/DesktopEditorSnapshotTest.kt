package io.github.mathumaker.yaps.desktop.editor

import androidx.activity.compose.DesktopBackDispatcher
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performMultiModalInput
import androidx.compose.ui.test.hasTestTag
import org.junit.Assert.assertEquals
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.github.mathumaker.yaps.core.designsystem.theme.YapsTheme
import io.github.mathumaker.yaps.desktop.DesktopEnvironment
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO

/**
 * Opens a real PC working copy in the PC editor off-screen and saves every tab to
 * build/snapshots/editor_*.png for visual QA. `YAPS_EDITOR_HOME` = a YAPS home with work/<id>/
 * (use a COPY: the editor saves into it).
 */
class DesktopEditorSnapshotTest {
    private val out = File("build/snapshots").apply { mkdirs() }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun everyTabRenders() {
        val home = System.getenv("YAPS_EDITOR_HOME").orEmpty()
        assumeTrue("Set YAPS_EDITOR_HOME", home.isNotBlank())
        val env = DesktopEnvironment(File(home), "TEST-PC")
        val projectId = env.workRoot.listFiles().orEmpty().first { File(it, "project.json").isFile }.name
        val session = EditorSession(projectId, "test", env)
        try {
            runDesktopComposeUiTest(width = 1600, height = 1000) {
                val back = DesktopBackDispatcher()
                setContent { YapsTheme(darkTheme = true) { EditorContent(session, back, onClosed = {}) } }
                fun settle(ms: Long) {
                    val end = System.currentTimeMillis() + ms
                    while (System.currentTimeMillis() < end) {
                        mainClock.advanceTimeBy(100)
                        waitForIdle()
                        Thread.sleep(100)
                    }
                }
                fun snap(name: String) {
                    // Dialogs are separate roots: save each (root 0 = the editor, 1.. = dialogs).
                    val roots = onAllNodes(isRoot()).fetchSemanticsNodes().size
                    for (r in 0 until roots) {
                        val img = onAllNodes(isRoot())[r].captureToImage().toAwtImage()
                        ImageIO.write(img, "png", File(out, "editor_$name${if (r == 0) "" else "_dialog$r"}.png"))
                    }
                }
                // Refine on the PC: Finger Remove -> mask editor; left-drag paints, wheel zooms, Esc leaves.
                fun refineWithMouse() {
                    onAllNodesWithText("Finger Remove")[0].performClick()
                    settle(8_000)
                    snap("2a_refine_finger_mask")
                    val st = session.viewModel.uiState.value
                    println("refine: fingerEditActive=${st.fingerEditActive} batch=${st.fingerReviewBatchMode}")
                    if (st.fingerEditActive) {
                        onAllNodes(isRoot())[0].performMouseInput {
                            moveTo(Offset(760f, 300f)); press()
                            for (k in 1..20) moveTo(Offset(760f + k * 6f, 300f + k * 4f))
                            release()
                        }
                        settle(1_000)
                        snap("2b_refine_brush_stroke")
                        onAllNodes(isRoot())[0].performMouseInput { moveTo(Offset(800f, 420f)); scroll(-3f) }
                        settle(1_000)
                        snap("2c_refine_wheel_zoom")
                    }
                    runOnIdle { back.dispatch() }
                    settle(2_000)
                    snap("2d_refine_after_esc")
                    if (session.viewModel.uiState.value.fingerEditActive) { runOnIdle { back.dispatch() }; settle(2_000) }
                }
                // Isolate Content: the same mask workspace, opened on the content layer; the mask
                // (everything around the page's content) appears, then Esc leaves without saving.
                fun isolateContent() {
                    onAllNodesWithText("Isolate Content")[0].performClick()
                    val st0 = session.viewModel.uiState.value
                    assertEquals(io.github.mathumaker.yaps.core.model.MaskLayer.CONTENT, st0.fingerEditLayer)
                    assertEquals(true, st0.fingerEditActive)
                    val pageId = st0.currentPage!!.pageId
                    waitUntil(timeoutMillis = 30_000) {
                        session.viewModel.uiState.value.activePages.first { it.pageId == pageId }.content.maskFile != null
                    }
                    settle(3_000)
                    snap("2e_refine_isolate_content")
                    runOnIdle { back.dispatch() }
                    settle(2_000)
                    if (session.viewModel.uiState.value.fingerEditActive) { runOnIdle { back.dispatch() }; settle(2_000) }
                    assertEquals(false, session.viewModel.uiState.value.fingerEditActive)
                }
                waitUntil(timeoutMillis = 20_000) { session.viewModel.uiState.value.manifest != null }
                settle(4_000)
                snap("1_crop")
                // PC input: -> = next page; mouse wheel up over the page = zoom toward the cursor.
                runOnIdle { handlePageKey(session.viewModel, Key.DirectionRight) }
                settle(3_000)
                assertEquals(1, session.viewModel.uiState.value.currentPageIndex)
                onAllNodes(isRoot())[0].performMouseInput {
                    moveTo(Offset(700f, 420f))
                    scroll(-4f)
                }
                settle(1_500)
                snap("1b_crop_page2_wheel_zoom")
                runOnIdle { handlePageKey(session.viewModel, Key.MoveHome) }
                settle(2_000)
                // Held-down arrow key: three presses with no pause must land exactly three pages on.
                fun rapidArrows(tab: String) {
                    val start = session.viewModel.uiState.value.currentPageIndex
                    repeat(3) {
                        runOnIdle { handlePageKey(session.viewModel, Key.DirectionRight) }
                        mainClock.advanceTimeBy(60)
                    }
                    settle(3_000)
                    assertEquals("$tab: 3 x ->", start + 3, session.viewModel.uiState.value.currentPageIndex)
                    snap("${tab}_after_3_arrows")
                    runOnIdle { handlePageKey(session.viewModel, Key.DirectionLeft) }
                    settle(2_000)
                    assertEquals("$tab: <-", start + 2, session.viewModel.uiState.value.currentPageIndex)
                    runOnIdle { handlePageKey(session.viewModel, Key.MoveHome) }
                    settle(2_000)
                }
                // Wheel up over the page opens the zoom view toward the cursor; wheel back out closes it.
                fun wheelZoom(tab: String) {
                    onAllNodes(isRoot())[0].performMouseInput { moveTo(Offset(600f, 380f)); scroll(-3f) }
                    settle(1_500)
                    val open = onAllNodes(hasTestTag("editor_zoom_overlay")).fetchSemanticsNodes().isNotEmpty()
                    snap("${tab}_wheel_zoom")
                    assertEquals("$tab: wheel opens the zoom view", true, open)
                    onAllNodes(isRoot())[0].performMouseInput { moveTo(Offset(600f, 380f)); scroll(30f) }
                    settle(1_500)
                    assertEquals("$tab: wheel out closes it", true, onAllNodes(hasTestTag("editor_zoom_overlay")).fetchSemanticsNodes().isEmpty())
                }
                rapidArrows("crop")
                for ((i, tab) in listOf("Refine", "Filters", "Arrange", "Export").withIndex()) {
                    onAllNodesWithText(tab)[0].performClick()
                    settle(4_000)
                    snap("${i + 2}_${tab.lowercase()}")
                    when (tab) {
                        "Refine" -> {
                            rapidArrows("refine")
                            wheelZoom("refine")
                            refineWithMouse()
                            isolateContent()
                            // "Detect all" (multi-page finger review) still pages with the arrow keys.
                            runOnIdle { session.viewModel.onStartBatchFingerReview(preserveManualMasks = true) }
                            settle(3_000)
                            assertEquals(true, session.viewModel.uiState.value.fingerReviewBatchMode)
                            rapidArrows("refine_detect_all")
                            runOnIdle { back.dispatch() }
                            settle(2_000)
                            if (session.viewModel.uiState.value.fingerEditActive) { runOnIdle { back.dispatch() }; settle(2_000) }
                        }
                        "Filters" -> {
                            rapidArrows("filters")
                            wheelZoom("filters")
                        }
                        "Arrange" -> {
                            // Ctrl + wheel: more pages per row (down), fewer (up).
                            val before = session.viewModel.uiState.value.arrangeColumns
                            onAllNodes(isRoot())[0].performMultiModalInput {
                                key { keyDown(Key.CtrlLeft) }
                                mouse { moveTo(Offset(800f, 500f)); scroll(4f) }
                                key { keyUp(Key.CtrlLeft) }
                            }
                            settle(2_000)
                            val after = session.viewModel.uiState.value.arrangeColumns
                            println("arrange columns: $before -> $after")
                            snap("4b_arrange_ctrl_wheel")
                            assertEquals(minOf(before + 4, 10), after)
                            onAllNodes(isRoot())[0].performMultiModalInput {
                                key { keyDown(Key.CtrlLeft) }
                                mouse { moveTo(Offset(800f, 500f)); scroll(-2f) }
                                key { keyUp(Key.CtrlLeft) }
                            }
                            settle(1_000)
                            assertEquals(minOf(before + 4, 10) - 2, session.viewModel.uiState.value.arrangeColumns)
                        }
                    }
                }
                // Export from the PC editor (the phone's export flow on the PC engine), timed.
                val t0 = System.currentTimeMillis()
                onAllNodesWithText("Export PDF", substring = true)[0].performClick()
                waitUntil(timeoutMillis = 30_000) { session.viewModel.uiState.value.exportProgress != null }
                settle(1_500)
                snap("6_export_progress")
                waitUntil(timeoutMillis = 300_000) {
                    Thread.sleep(200)
                    session.viewModel.uiState.value.let { it.exportProgress == null && it.lastExportedRecord != null }
                }
                val rec = session.viewModel.uiState.value.lastExportedRecord!!
                val pdf = File(env.workRoot, "$projectId/${rec.file}")
                println("export: ${rec.file} ${rec.pageCount} pages ${pdf.length() / 1024} KB in ${System.currentTimeMillis() - t0} ms")
                check(pdf.isFile && pdf.length() > 0)
                settle(1_500)
                snap("7_export_done")
                // Esc on the editor = the phone's Back: the save dialog.
                runOnIdle { back.dispatch() }
                settle(1_500)
                snap("8_back_save_dialog")
            }
        } finally {
            session.close()
        }
    }
}
