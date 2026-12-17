package io.github.mathumaker.yaps.link

import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** What an open editor offers the PC Link (see [LinkEditorRegistry]). */
interface LinkEditorHooks {
    /** Flush debounced edits to `project.json`, stop the scan's pipeline work and any export. */
    suspend fun quiesceForLink()

    /** The PC replaced the scan's files: drop every in-memory copy and reload. */
    fun reloadAfterCheckin()
}

/**
 * Lets the link reach the editor that has a scan open, so a checkout first saves pending edits
 * (Trap 4: every exit path flushes) and a check-in refreshes the open editor.
 */
@Singleton
class LinkEditorRegistry @Inject constructor() {
    private val editors = ConcurrentHashMap<String, LinkEditorHooks>()

    fun register(projectId: String, hooks: LinkEditorHooks) {
        editors[projectId] = hooks
    }

    fun unregister(projectId: String, hooks: LinkEditorHooks) {
        editors.remove(projectId, hooks)
    }

    suspend fun quiesce(projectId: String) {
        editors[projectId]?.quiesceForLink()
    }

    fun afterCheckin(projectId: String) {
        editors[projectId]?.reloadAfterCheckin()
    }
}
