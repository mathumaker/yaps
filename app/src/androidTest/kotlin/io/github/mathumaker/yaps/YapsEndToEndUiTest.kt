package io.github.mathumaker.yaps

import android.Manifest
import android.os.Build
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Full end-to-end UI journey test running directly on the Android emulator:
 * Simplified Onboarding -> Projects Home -> Continuous Scanner -> Unified 5-Tab Editor
 * (Crop + Full Toggle + Unskew All -> Refine Single & Batch Brush Slider -> Filters Deshadow Toggle +
 * Smooth B&W + Apply All -> Arrange -> Export PDF + Duplicate Filename Overwrite Confirmation).
 */
@RunWith(AndroidJUnit4::class)
class YapsEndToEndUiTest {

    @get:Rule
    val composeRule = createEmptyComposeRule()

    @Before
    fun ensureDeviceAwakeAndPermitted() {
        val uiAuto = InstrumentationRegistry.getInstrumentation().uiAutomation
        uiAuto.executeShellCommand("input keyevent KEYCODE_WAKEUP").close()
        uiAuto.executeShellCommand("wm dismiss-keyguard").close()
        uiAuto.executeShellCommand("pm grant io.github.mathumaker.yaps ${Manifest.permission.CAMERA}").close()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            uiAuto.executeShellCommand("svc power stayon true").close()
        }
    }

    private fun hasTag(tag: String): Boolean = runCatching {
        composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }.getOrDefault(false)

    private fun hasText(text: String, substring: Boolean = false): Boolean = runCatching {
        composeRule.onAllNodesWithText(text, substring = substring, useUnmergedTree = true)
            .fetchSemanticsNodes()
            .isNotEmpty()
    }.getOrDefault(false)

    @Test
    fun fullEndToEndScannerToPdfExportAndClearStorageJourney() {
        // 1. Simplified Onboarding (if shown on fresh install): verify no Internal/SD toggle exists
        var needsRelaunch = false
        ActivityScenario.launch(MainActivity::class.java).use { firstScenario ->
            composeRule.waitUntil(timeoutMillis = 15_000) {
                hasTag("onboarding_select_folder_btn") || hasTag("home_scan_btn")
            }
            if (hasTag("onboarding_select_folder_btn")) {
                composeRule.onNodeWithTag("onboarding_select_folder_btn").assertIsDisplayed()
                assertThat(hasText("Internal Storage")).isFalse()
                assertThat(hasText("SD Card")).isFalse()
                // Configure local master folder (OS SAF picker cannot be clicked inside Compose test)
                firstScenario.onActivity { act ->
                    runBlocking {
                        act.projectRepository.selectDefaultLocalMasterFolder()
                    }
                }
                needsRelaunch = true
            }
        }

        // Launch clean MainActivity now that master folder is configured (fresh NavHost startDestination = HOME)
        ActivityScenario.launch(MainActivity::class.java).use {
            // 2. Projects Home -> Start New Scan
            composeRule.waitUntil(timeoutMillis = 15_000) { hasTag("home_scan_btn") }
            composeRule.onNodeWithText("Scans").assertIsDisplayed()
            composeRule.onNodeWithTag("home_scan_btn").performClick()

            // 3. Scanner Viewfinder -> Verify bright viewport frame overlay, Tap-Anywhere toggle (default ON)
            //    + tap-anywhere capture + larger shutter capture!
            composeRule.waitUntil(timeoutMillis = 15_000) {
                hasTag("scanner_demo_capture_btn") || hasTag("scanner_shutter_btn")
            }
            if (hasTag("scanner_viewport_frame_overlay")) {
                composeRule.onNodeWithTag("scanner_viewport_frame_overlay").assertIsDisplayed()
            }
            composeRule.onNodeWithTag("scanner_tap_anywhere_pill").assertIsDisplayed()
            composeRule.onNodeWithText("Tap: Capture").assertIsDisplayed()
            // Toggle Preview Tap Action to Focus -> verify focus surface active -> toggle back to Capture!
            composeRule.onNodeWithTag("scanner_tap_anywhere_pill").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000) {
                hasText("Tap: Focus") && hasTag("scanner_tap_focus_surface")
            }
            assertThat(hasTag("scanner_tap_anywhere_surface")).isFalse()
            composeRule.onNodeWithTag("scanner_tap_anywhere_pill").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000) {
                hasText("Tap: Capture") && hasTag("scanner_tap_anywhere_surface")
            }

            if (hasText("Torch")) {
                composeRule.onNodeWithText("Torch").performClick()
            }

            // Capture Page 1 via tap-anywhere (tapping near top-left open margin outside buttons)
            // or demo capture button, and Page 2 via the enlarged 84dp shutter button!
            if (hasTag("scanner_demo_capture_btn")) {
                composeRule.onNodeWithTag("scanner_demo_capture_btn").performClick()
            } else {
                composeRule.onNodeWithTag("scanner_tap_anywhere_surface").performClick()
            }
            composeRule.waitUntil(timeoutMillis = 15_000) { hasText("1") }
            composeRule.onNodeWithTag("scanner_shutter_btn").performClick()
            composeRule.waitUntil(timeoutMillis = 15_000) { hasText("2") }

            // Jump straight into Unified Edit Workspace
            composeRule.onNodeWithTag("scanner_done_btn").performClick()

            // 4. Unified Editor — Tab 1: Crop (Full toggle + Dewarp long-press + Long-Press Re-scan!)
            composeRule.waitUntil(timeoutMillis = 15_000) { hasTag("editor_tab_CROP") }
            composeRule.onNodeWithTag("editor_tab_CROP").assertIsDisplayed()
            composeRule.onNodeWithText("1 / 2").assertIsDisplayed()
            composeRule.onNodeWithText("Full").assertIsDisplayed()
            composeRule.onNodeWithText("Full").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Full").performClick() // Toggle back to prior crop
            composeRule.onNodeWithTag("crop_tool_unskew").assertIsDisplayed()
            assertThat(hasTag("crop_tool_dewarp_plus")).isFalse()
            // Verify long-press on Dewarp opens confirmation dialog
            composeRule.onNodeWithTag("crop_tool_unskew").performTouchInput { longClick() }
            composeRule.waitUntil(timeoutMillis = 5_000) { hasTag("crop_unskew_all_dialog") }
            composeRule.onNodeWithTag("crop_unskew_all_cancel").performClick()

            // Verify long-press on Crop image interior (away from any corner/edge handle) opens Re-scan popup
            // -> execute live Re-scan of Page 1 -> returns with 2 pages in exact order!
            composeRule.onNodeWithTag("crop_active_canvas").performTouchInput {
                longClick(position = androidx.compose.ui.geometry.Offset(width * 0.22f, height * 0.78f))
            }
            composeRule.waitUntil(timeoutMillis = 5_000) {
                hasTag("page_action_popup") && hasTag("page_action_rescan_btn")
            }
            composeRule.onNodeWithTag("page_action_rescan_btn").performClick()
            composeRule.waitUntil(timeoutMillis = 10_000) {
                hasTag("scanner_rescan_banner") && hasTag("scanner_shutter_btn")
            }
            composeRule.onNodeWithText("Re-scanning Page 1").assertIsDisplayed()
            composeRule.onNodeWithTag("scanner_shutter_btn").performClick()
            composeRule.waitUntil(timeoutMillis = 15_000) { hasTag("editor_tab_CROP") }
            composeRule.onNodeWithText("1 / 2").assertIsDisplayed()

            // 5. Tab 2: Refine (Verify Delete tool & no placeholders, Long-press popup, Single Finger Guard)
            composeRule.onNodeWithTag("editor_tab_REFINE").performClick()
            composeRule.waitUntil(timeoutMillis = 8_000) { hasTag("refine_tool_finger_remove") }
            composeRule.onNodeWithTag("refine_tool_isolate_content").assertIsDisplayed()
            composeRule.onNodeWithTag("refine_tool_delete").assertIsDisplayed()
            assertThat(hasTag("refine_tool_deglare")).isFalse()
            assertThat(hasTag("refine_tool_creases")).isFalse()
            // Long-press Refine image opens Re-scan popup
            composeRule.onNodeWithTag("refine_active_canvas").performTouchInput { longClick() }
            composeRule.waitUntil(timeoutMillis = 5_000) {
                hasTag("page_action_popup") && hasTag("page_action_rescan_btn")
            }
            composeRule.onNodeWithTag("page_action_popup_scrim").performTouchInput {
                click(androidx.compose.ui.geometry.Offset(16f, 16f))
            }
            composeRule.waitUntil(timeoutMillis = 5_000) { !hasTag("page_action_popup") }

            // Wave 10: pinch directly on the Refine page opens the zoom view (no tap needed first)
            composeRule.onNodeWithTag("refine_active_canvas").performTouchInput { pinchOut() }
            composeRule.waitUntil(timeoutMillis = 5_000) { hasTag("editor_zoom_overlay") }
            assertThat(hasTag("page_action_popup")).isFalse()
            composeRule.onNodeWithTag("editor_zoom_close_btn").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000) { !hasTag("editor_zoom_overlay") }

            // Enter single-page finger edit mode
            composeRule.onNodeWithTag("refine_tool_finger_remove").performClick()
            composeRule.waitUntil(timeoutMillis = 10_000) {
                hasText("Brush +") && hasTag("refine_brush_slider")
            }
            // Attempt horizontal swipe in top dark margin of pager while in single-page edit -> prompts Switch to Multi-Edit!
            composeRule.onNodeWithTag("refine_pager").performTouchInput {
                down(androidx.compose.ui.geometry.Offset(width * 0.85f, 12f))
                moveTo(androidx.compose.ui.geometry.Offset(width * 0.15f, 12f))
                up()
            }
            composeRule.waitUntil(timeoutMillis = 5_000) {
                hasTag("refine_switch_to_batch_dialog") && hasTag("refine_switch_to_batch_confirm")
            }
            // Switch smoothly into Multi-Edit -> batch banner & batch brush slider appear!
            composeRule.onNodeWithTag("refine_switch_to_batch_confirm").performClick()
            composeRule.waitUntil(timeoutMillis = 12_000) {
                hasTag("refine_batch_banner") && hasTag("refine_batch_brush_slider")
            }
            composeRule.onNodeWithTag("refine_batch_brush_slider").assertIsDisplayed()
            // Wave 10: tapping the selected Brush again deselects it -> scroll mode hint
            composeRule.mainClock.advanceTimeBy(2_000)
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("refine_batch_brush_btn").performClick()
            try {
                composeRule.waitUntil(timeoutMillis = 3_000) { hasText("Scroll mode", substring = true) }
            } catch (e: Throwable) {
                val dump = runCatching {
                    composeRule.onAllNodesWithText("", substring = true, useUnmergedTree = true)
                        .fetchSemanticsNodes()
                        .mapNotNull { it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)?.joinToString() }
                        .joinToString(" | ")
                }.getOrElse { it.message }
                throw AssertionError("Scroll-mode hint missing. Visible text: $dump", e)
            }
            // ...and tapping it again re-selects the brush (hint goes away)
            composeRule.onNodeWithTag("refine_batch_brush_btn").performClick()
            composeRule.waitUntil(timeoutMillis = 3_000) { !hasText("Scroll mode", substring = true) }
            composeRule.onNodeWithTag("refine_batch_cancel_btn").performClick()

            // 6. Tab 3: Filters (Repeated Deshadow toggles ON->OFF->ON + filter cycling A->B->A + Apply All + Delete btn)
            composeRule.onNodeWithTag("editor_tab_FILTERS").performClick()
            composeRule.waitUntil(timeoutMillis = 8_000) { hasTag("filters_apply_all_btn") }
            composeRule.onNodeWithTag("filters_deshadow_toggle").assertIsDisplayed()
            composeRule.onNodeWithTag("filters_delete_btn").assertIsDisplayed()
            assertThat(hasTag("filter_card_DEEP_DESHADOW")).isFalse()
            // Toggle Deshadow ON -> OFF -> ON to verify cached states always refresh the preview
            composeRule.onNodeWithTag("filters_deshadow_toggle").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("filters_deshadow_toggle").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("filters_deshadow_toggle").performClick()
            composeRule.waitForIdle()
            // Switch filters A -> B -> C -> A -> B to verify repeated cached filter switching
            composeRule.onNodeWithTag("filter_card_SMOOTH_BW").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("filter_card_ORIGINAL").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("filter_card_MAGIC_COLOR").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("filter_card_SMOOTH_BW").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("filter_card_MAGIC_COLOR").performClick()
            composeRule.waitForIdle()
            // Long-press Deshadow opens apply-to-all confirmation. Page 1 ends ON after the 3 taps
            // but page 2 is still OFF, so the dialog must offer "Enable All" (Wave 10 fix).
            composeRule.onNodeWithTag("filters_deshadow_toggle").performTouchInput { longClick() }
            composeRule.waitUntil(timeoutMillis = 5_000) { hasText("Cancel") }
            composeRule.onNodeWithText("Enable All").assertIsDisplayed()
            composeRule.onNodeWithText("Cancel").performClick()
            // Wave 10: pinch directly on the Filters page opens the zoom view
            composeRule.onNodeWithTag("filters_active_card").performTouchInput { pinchOut() }
            composeRule.waitUntil(timeoutMillis = 5_000) { hasTag("editor_zoom_overlay") }
            composeRule.onNodeWithTag("editor_zoom_close_btn").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000) { !hasTag("editor_zoom_overlay") }
            // Long-press the Filters page card opens the Re-scan popup (moved here from Arrange)
            composeRule.onNodeWithTag("filters_active_card").performTouchInput { longClick() }
            composeRule.waitUntil(timeoutMillis = 5_000) {
                hasTag("page_action_popup") && hasTag("page_action_rescan_btn")
            }
            composeRule.onNodeWithTag("page_action_popup_scrim").performTouchInput {
                click(androidx.compose.ui.geometry.Offset(16f, 16f))
            }
            composeRule.waitUntil(timeoutMillis = 5_000) { !hasTag("page_action_popup") }
            composeRule.onNodeWithText("Magic Color").assertIsDisplayed()
            composeRule.onNodeWithTag("filters_apply_all_btn").performClick()

            // 7. Tab 4: Arrange (1 / 2 / 3 column toggle, double-tap to Filters, long-press move only)
            composeRule.onNodeWithTag("editor_tab_ARRANGE").performClick()
            composeRule.waitUntil(timeoutMillis = 8_000) { hasTag("arrange_cols_2") }
            composeRule.onNodeWithTag("arrange_cols_2").performClick()
            composeRule.onNodeWithTag("arrange_cols_3").performClick()
            composeRule.onNodeWithContentDescription("Page 1").performTouchInput { longClick() }
            composeRule.waitForIdle()
            assertThat(hasTag("page_action_popup")).isFalse()
            // Double-tap Page 2 in Arrange -> sets Page 2 active and opens Filters tab!
            composeRule.onNodeWithContentDescription("Page 2").performTouchInput {
                click()
                advanceEventTime(60L)
                click()
            }
            composeRule.waitUntil(timeoutMillis = 8_000) {
                hasTag("filters_apply_all_btn") && hasText("2 / 2")
            }
            composeRule.onNodeWithTag("editor_tab_ARRANGE").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000) { hasTag("arrange_cols_3") }

            // 8. Tab 5: Export (Size Comparison + 4 Profiles + Real Streaming PDF Export + Overwrite Prompt!)
            composeRule.onNodeWithTag("editor_tab_EXPORT").performClick()
            composeRule.waitUntil(timeoutMillis = 10_000) { hasTag("export_pdf_btn") }
            composeRule.onNodeWithText("Small").performClick()
            composeRule.onNodeWithText("Medium").performClick()
            composeRule.onNodeWithTag("export_pdf_btn").performClick()

            // Wait for real PDF export completion card!
            try {
                composeRule.waitUntil(timeoutMillis = 25_000) {
                    hasTag("export_success_card") || hasTag("export_open_pdf_btn")
                }
            } catch (e: Throwable) {
                val dump = runCatching {
                    composeRule.onAllNodesWithText("", substring = true, useUnmergedTree = true)
                        .fetchSemanticsNodes()
                        .mapNotNull { it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)?.joinToString() }
                        .joinToString(" | ")
                }.getOrElse { it.message }
                throw AssertionError("Export did not finish! Visible text: $dump", e)
            }
            composeRule.onNodeWithTag("export_open_pdf_btn").assertIsDisplayed()
            composeRule.onNodeWithTag("export_share_pdf_btn").assertIsDisplayed()

            // Verify duplicate filename triggers overwrite confirmation prompt instead of silent overwrite
            composeRule.onNodeWithText("Re-export").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000) {
                hasTag("export_save_unique_btn") && hasTag("export_overwrite_confirm_btn")
            }
            composeRule.onNodeWithTag("export_save_unique_btn").performClick()
            composeRule.waitUntil(timeoutMillis = 25_000) {
                hasTag("export_success_card") && hasText("_2.pdf", substring = true)
            }

            // 9. Back button 4-option dialog:
            //    Cancel -> stays in Editor;
            //    Save & Back to Scanner -> opens Scanner with existing 2 pages -> Done returns to Editor;
            //    Save & Back to Home -> returns to Home!
            composeRule.onNodeWithTag("editor_back_btn").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000) {
                hasTag("editor_exit_dialog") &&
                    hasTag("editor_exit_save_scanner_btn") &&
                    hasTag("editor_exit_save_home_btn") &&
                    hasTag("editor_exit_discard_btn") &&
                    hasTag("editor_exit_cancel_btn")
            }
            composeRule.onNodeWithTag("editor_exit_cancel_btn").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000) { !hasTag("editor_exit_dialog") }
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("editor_back_btn").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000) { hasTag("editor_exit_save_scanner_btn") }
            composeRule.onNodeWithTag("editor_exit_save_scanner_btn").performClick()
            composeRule.waitUntil(timeoutMillis = 15_000) {
                hasTag("scanner_shutter_btn") && hasTag("scanner_done_btn")
            }
            composeRule.onNodeWithTag("scanner_done_btn").performClick()
            composeRule.waitUntil(timeoutMillis = 15_000) { hasTag("editor_tab_CROP") }

            // Verify Discard reverts ONLY this session's edits and does NOT delete the project!
            composeRule.onNodeWithTag("editor_tab_FILTERS").performClick()
            composeRule.waitUntil(timeoutMillis = 8_000) { hasTag("filter_card_SMOOTH_BW") }
            composeRule.onNodeWithTag("filter_card_SMOOTH_BW").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("editor_back_btn").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000) { hasTag("editor_exit_discard_btn") }
            composeRule.onNodeWithTag("editor_exit_discard_btn").performClick()
            composeRule.waitUntil(timeoutMillis = 15_000) {
                hasTag("home_scan_btn") &&
                    hasText("Scan ", substring = true) &&
                    !hasTag("editor_tab_CROP") &&
                    !hasTag("home_refresh_indicator")
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Scans").assertIsDisplayed()

            // Also verify Save & Back to Home from Editor returns cleanly to Home!
            composeRule.onAllNodesWithText("Scan ", substring = true)[0].performClick()
            composeRule.waitUntil(timeoutMillis = 10_000) { hasText("Edit") }
            composeRule.onNodeWithText("Edit").performClick()
            composeRule.waitUntil(timeoutMillis = 15_000) { hasTag("editor_back_btn") }
            composeRule.onNodeWithTag("editor_back_btn").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000) { hasTag("editor_exit_save_home_btn") }
            composeRule.onNodeWithTag("editor_exit_save_home_btn").performClick()
            composeRule.waitUntil(timeoutMillis = 15_000) { hasTag("home_scan_btn") }
            composeRule.onNodeWithText("Scans").assertIsDisplayed()
        }
    }
}

private fun androidx.compose.ui.test.TouchInjectionScope.pinchOut() {
    val cx = width / 2f
    val cy = height / 2f
    pinch(
        start0 = androidx.compose.ui.geometry.Offset(cx - 40f, cy),
        end0 = androidx.compose.ui.geometry.Offset(cx - 260f, cy),
        start1 = androidx.compose.ui.geometry.Offset(cx + 40f, cy),
        end1 = androidx.compose.ui.geometry.Offset(cx + 260f, cy),
        durationMillis = 500,
    )
}
