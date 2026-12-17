package io.github.mathumaker.yaps.desktop

import androidx.activity.compose.DesktopBackDispatcher
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import io.github.mathumaker.yaps.core.designsystem.theme.YapsTheme
import io.github.mathumaker.yaps.desktop.adb.Adb
import io.github.mathumaker.yaps.desktop.editor.EditorContent
import io.github.mathumaker.yaps.desktop.editor.EditorSession
import io.github.mathumaker.yaps.desktop.editor.handleEditorKey
import io.github.mathumaker.yaps.desktop.ui.CloseDialog
import io.github.mathumaker.yaps.desktop.ui.ScansHome
import kotlin.system.exitProcess

/**
 * YAPS for Windows: one window, like the phone app. The Scans list (phone + this PC); clicking a
 * scan copies it from the phone if needed and opens the phone's editor in the same window; leaving
 * the editor (Esc / Save & Close) comes back to the list. The phone keeps the only lasting copy:
 * closing YAPS sends back or discards what is still here and deletes every scan file on the PC.
 */
fun main(args: Array<String>) {
    if (args.firstOrNull() == "cli") {
        exitProcess(Cli.run(args.drop(1)))
    }
    val env = DesktopEnvironment.default()
    val adbFile = Adb.locate()
    val controller = LinkController(
        bridge = adbFile?.let { AdbPhoneBridge(Adb(it.absolutePath)) },
        env = env,
        adbPath = adbFile?.absolutePath,
    )
    application {
        val windowState = rememberWindowState(placement = WindowPlacement.Maximized)
        var editor by remember { mutableStateOf<EditorSession?>(null) }
        var back by remember { mutableStateOf(DesktopBackDispatcher()) }
        val systemDark = isSystemInDarkTheme()
        var darkOverride by remember { mutableStateOf<Boolean?>(null) }
        var closing by remember { mutableStateOf(false) }
        val dark = darkOverride ?: systemDark

        fun closeEditor() {
            editor?.close()
            editor = null
            controller.refreshSoon()
        }

        Window(
            onCloseRequest = {
                if (editor != null) {
                    // The phone's Back: the editor's own save / leave handling first.
                    back.dispatch()
                } else if (controller.heldCopies().isEmpty()) {
                    controller.deleteAllLocalData()
                    controller.close()
                    exitApplication()
                } else {
                    // Scans still on this PC: send back or discard them, then delete (CloseDialog).
                    closing = true
                }
            },
            title = editor?.let { "YAPS · ${it.title}" } ?: "YAPS",
            icon = painterResource("yaps.png"),
            state = windowState,
            onPreviewKeyEvent = { e -> editor?.let { handleEditorKey(it, back, e) } ?: false },
        ) {
            DisposableEffect(Unit) {
                controller.start()
                onDispose { }
            }
            YapsTheme(darkTheme = dark) {
                val session = editor
                if (session != null) {
                    key(session) { EditorContent(session, back, onClosed = ::closeEditor) }
                } else {
                    ScansHome(
                        controller = controller,
                        onOpenEditor = { row ->
                            back = DesktopBackDispatcher()
                            editor = EditorSession(row.projectId, row.name, env)
                        },
                        onToggleTheme = { darkOverride = !dark },
                    )
                    if (closing) {
                        CloseDialog(
                            controller = controller,
                            onExit = {
                                controller.close()
                                exitApplication()
                            },
                            onCancel = { closing = false },
                        )
                    }
                }
            }
        }
    }
}
