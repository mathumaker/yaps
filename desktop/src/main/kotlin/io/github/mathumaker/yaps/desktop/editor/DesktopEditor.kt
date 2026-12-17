package io.github.mathumaker.yaps.desktop.editor

import android.view.View
import androidx.activity.compose.DesktopBackDispatcher
import androidx.activity.compose.LocalDesktopBackDispatcher
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.ViewModelStore
import io.github.mathumaker.yaps.core.model.EditTab
import io.github.mathumaker.yaps.core.pdf.LivePdfSizeEstimator
import io.github.mathumaker.yaps.core.storage.SettingsRepository
import io.github.mathumaker.yaps.desktop.DesktopEnvironment
import io.github.mathumaker.yaps.desktop.engine.DesktopPipeline
import io.github.mathumaker.yaps.link.LinkEditorRegistry
import io.github.mathumaker.yaps.ui.editor.EditorViewModel
import io.github.mathumaker.yaps.ui.editor.UnifiedEditorScreen
import java.io.File

/**
 * One open scan on the PC: the phone's EditorViewModel over the PC working copy, with the PC
 * engine (GPU + all cores) doing every render. Closing it clears the view model (stops the scan's
 * background work, like leaving the editor on the phone) and shuts the engine down.
 */
class EditorSession(val projectId: String, val title: String, env: DesktopEnvironment) : AutoCloseable {
    private val pipeline = DesktopPipeline(
        File(env.home, "engine"),
        { id ->
            runCatching { io.github.mathumaker.yaps.core.link.LinkPaths.resolveSafeChild(env.workRoot, id, "projectId") }
                .getOrNull()?.takeIf { it.isDirectory }
        },
    )
    val context get() = pipeline.context
    private val store = ViewModelStore()
    val viewModel = EditorViewModel(
        appContext = pipeline.context,
        projectRepository = pipeline.repository,
        settingsRepository = SettingsRepository(),
        orchestrator = pipeline.orchestrator,
        androidPdfPageEncoder = pipeline.pdfEncoder,
        livePdfSizeEstimator = LivePdfSizeEstimator(),
        linkEditorRegistry = LinkEditorRegistry(),
    ).also { store.put("editor", it) }

    override fun close() {
        store.clear()
        pipeline.close()
    }
}

/**
 * PC keys while the editor is open (the window's preview handler, so a focused button or slider
 * can't swallow them):
 * - Esc = the phone's Back: the editor's own back handling (cancel a mask edit, pause an export, or
 *   the save dialog), so leaving always saves exactly like on the phone;
 * - <- -> / Page Up / Page Down / Home / End page through Crop, Refine and Filters ([handlePageKey]).
 */
fun handleEditorKey(session: EditorSession, back: DesktopBackDispatcher, e: KeyEvent): Boolean {
    if (e.type != KeyEventType.KeyDown) return false
    if (e.key == Key.Escape) return back.dispatch()
    if (e.isCtrlPressed || e.isAltPressed || e.isShiftPressed) return false
    return handlePageKey(session.viewModel, e.key)
}

/**
 * PC page navigation for the paged tabs (Crop / Refine / Filters): <- -> and Page Up / Down step a
 * page, Home / End jump to the ends. The pagers follow the editor's page index like on the phone.
 * Not while ONE page's finger mask is being edited (the phone locks the pager then too); the
 * multi-page finger review ("detect all") pages like normal, as swipes do on the phone.
 */
fun handlePageKey(viewModel: EditorViewModel, key: Key): Boolean {
    val s = viewModel.uiState.value
    if (s.activeTab !in setOf(EditTab.CROP, EditTab.REFINE, EditTab.FILTERS)) return false
    val singlePageMaskEdit = s.fingerEditActive && !s.fingerReviewBatchMode
    if (singlePageMaskEdit || s.activePages.isEmpty()) return false
    val target = when (key) {
        Key.DirectionRight, Key.PageDown -> s.currentPageIndex + 1
        Key.DirectionLeft, Key.PageUp -> s.currentPageIndex - 1
        Key.MoveHome -> 0
        Key.MoveEnd -> s.activePages.lastIndex
        else -> return false
    }
    viewModel.onPageSelected(target.coerceIn(0, s.activePages.lastIndex))
    return true
}

/** The editor itself (also rendered off-screen by DesktopEditorSnapshotTest). */
@Composable
fun EditorContent(session: EditorSession, back: DesktopBackDispatcher, onClosed: () -> Unit) {
    // Inside the app's YapsTheme (Main.kt), which follows the light / dark toggle.
    val view = remember(session) { View(session.context) }
    val lifecycleOwner = remember(session) { ResumedLifecycleOwner() }
    CompositionLocalProvider(
        androidx.lifecycle.compose.LocalLifecycleOwner provides lifecycleOwner,
        LocalDesktopBackDispatcher provides back,
        LocalContext provides session.context,
        LocalView provides view,
    ) {
        UnifiedEditorScreen(
            projectId = session.projectId,
            initialTab = "CROP",
            initialPageId = "",
            onBackToHome = onClosed,
            onBackToScanner = { onClosed() },
            onRescanPage = { _, _ -> },
            onDiscardExit = onClosed,
            viewModel = session.viewModel,
            scannerAvailable = false,
            saveAndLeaveLabel = "Save & Back to Scans",
        )
    }
}

/** The editor is "resumed" for as long as its window is open (collectAsStateWithLifecycle, LifecycleEventEffect). */
private class ResumedLifecycleOwner : androidx.lifecycle.LifecycleOwner {
    private val registry = androidx.lifecycle.LifecycleRegistry.createUnsafe(this).apply {
        currentState = androidx.lifecycle.Lifecycle.State.RESUMED
    }
    override val lifecycle: androidx.lifecycle.Lifecycle get() = registry
}
