package io.github.mathumaker.yaps.core.link

import io.github.mathumaker.yaps.core.model.ProcessedRecord
import io.github.mathumaker.yaps.core.model.ProjectManifest
import io.github.mathumaker.yaps.core.model.maskFiles

/**
 * What "Continue on PC" copies: everything the scan holds except the page renders (the JPEGs in
 * `processed/`), which are most of a scan's size and which the PC engine re-renders on demand:
 * - `project.json`, `source/` and any other scan metadata;
 * - every finger mask a page uses (hand-painted or auto-detected: ~1 KB each, so nothing is
 *   re-detected on the PC);
 * - exported PDFs (`output/`).
 */
object CheckoutPlan {
    fun shouldPull(rel: String, manifest: ProjectManifest?): Boolean {
        val norm = LinkPaths.normalize(rel)
        if (norm == LinkProtocol.MANIFEST_FILE) return true
        if (norm.substringBefore('/') != LinkProtocol.PROCESSED_DIR) return true
        return manifest != null && norm in maskFiles(manifest)
    }

    /** The masks pages point at (masks no page uses any more are left on the phone). */
    fun maskFiles(manifest: ProjectManifest): Set<String> =
        manifest.pages
            .flatMap { p -> p.maskFiles() }
            .mapNotNull { runCatching { LinkPaths.normalize(it) }.getOrNull() }
            .toSet()

    /**
     * Makes the PC copy's manifest match what was copied: processed records whose render is not on
     * the PC are cleared, so the engine renders those pages again when they are needed.
     */
    fun prepareManifest(manifest: ProjectManifest, present: (String) -> Boolean): ProjectManifest =
        manifest.copy(
            pages = manifest.pages.map { page ->
                val proc = page.processed.file
                if (proc != null && !present(proc)) page.copy(processed = ProcessedRecord()) else page
            },
        )
}
