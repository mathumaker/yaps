package io.github.mathumaker.yaps.desktop

import io.github.mathumaker.yaps.core.link.DeviceFileTransfer
import io.github.mathumaker.yaps.core.link.LinkPaths
import io.github.mathumaker.yaps.core.link.LinkProjectInfo
import io.github.mathumaker.yaps.core.link.LinkProtocol
import io.github.mathumaker.yaps.core.link.WorkingCopy
import io.github.mathumaker.yaps.core.model.ProjectManifest
import io.github.mathumaker.yaps.core.model.ProjectSummary
import kotlinx.serialization.json.Json
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import javax.imageio.ImageIO

/**
 * The card data of the Scans list (thumbnail, size, page / render / PDF counts), like the phone's
 * home screen. Phone scans: their project.json and first page image are pulled once per change
 * (the list's `updatedAt`) into `<home>/previews/<projectId>/`, so the list fills in without
 * copying any scan. Scans on this PC are read from their working copy.
 */
class ScanPreviews(private val root: File) {
    private val json = Json { ignoreUnknownKeys = true }

    private fun dir(projectId: String): File = LinkPaths.resolveSafeChild(root, projectId, "previewKey")

    /** What the last pull left for [projectId], or null. */
    fun cached(projectId: String): ProjectSummary? {
        val d = dir(projectId)
        val m = readManifest(File(d, LinkProtocol.MANIFEST_FILE)) ?: return null
        return summarize(m, File(d, THUMB).takeIf { it.isFile }, File(d, LinkProtocol.MANIFEST_FILE).length())
    }

    /** True when the phone scan changed since its preview was pulled. */
    fun isStale(info: LinkProjectInfo): Boolean =
        File(dir(info.projectId), STAMP).let { !it.isFile || it.readText() != stampOf(info) }

    /**
     * Pulls project.json and the first page's image of a phone scan and makes the thumbnail.
     * Throws [IOException] when the phone is gone.
     */
    fun pullFromPhone(info: LinkProjectInfo, transfer: DeviceFileTransfer): ProjectSummary? {
        val path = info.path ?: return null
        val d = dir(info.projectId).apply { mkdirs() }
        val manifestFile = File(d, LinkProtocol.MANIFEST_FILE)
        val part = File(d, "project.json.part")
        transfer.pull("$path/${LinkProtocol.MANIFEST_FILE}", part)
        val m = readManifest(part) ?: return null
        part.renameTo(manifestFile.also { it.delete() })
        val thumb = File(d, THUMB)
        val safeRel = thumbnailRel(m)?.let { r -> runCatching { LinkPaths.normalize(r) }.getOrNull() }
        if (safeRel == null) {
            thumb.delete()
        } else {
            val img = File(d, "page.part")
            try {
                transfer.pull("$path/$safeRel", img)
                if (!makeThumbnail(img, thumb)) thumb.delete()
            } finally {
                img.delete()
            }
        }
        File(d, STAMP).writeText(stampOf(info))
        return summarize(m, thumb.takeIf { it.isFile }, manifestFile.length())
    }

    /**
     * Renders thumbnail and summary stats for a local/USB scan folder directly into
     * `<home>/previews/<cacheKey>/` without copying the scan.
     */
    fun previewFromLocalFolder(cacheKey: String, projectFolder: File): ProjectSummary? {
        val manifestFile = File(projectFolder, LinkProtocol.MANIFEST_FILE)
        if (!manifestFile.isFile) return null
        val m = readManifest(manifestFile) ?: return null
        val d = dir(cacheKey)
        val rel = thumbnailRel(m)
        val srcImage = rel?.let { r ->
            runCatching { File(projectFolder, LinkPaths.normalize(r)) }.getOrNull()
        }?.takeIf { it.isFile }
        val key = "${m.updatedAt}|${m.activePages().size}|${srcImage?.length() ?: 0}|${srcImage?.lastModified() ?: 0}|${manifestFile.length()}"
        val thumb = File(d, THUMB)
        val stamp = File(d, STAMP)
        if (srcImage == null) {
            thumb.delete()
            d.mkdirs()
            stamp.writeText(key)
        } else if (!thumb.isFile || !stamp.isFile || stamp.readText() != key) {
            d.mkdirs()
            if (makeThumbnail(srcImage, thumb)) stamp.writeText(key) else thumb.delete()
        }
        return summarize(m, thumb.takeIf { it.isFile }, manifestFile.length())
            .copy(folderName = projectFolder.name)
    }

    /** A scan on this PC: its working copy's manifest; the PC's render of page 1 when there is one. */
    fun local(projectId: String, wc: WorkingCopy, fallbackCacheKey: String? = null): ProjectSummary? {
        val m = wc.readManifest() ?: return null
        val d = dir(projectId)
        val rel = thumbnailRel(m)?.let { r -> runCatching { LinkPaths.normalize(r) }.getOrNull() }
        val localImage = rel?.let { wc.file(it) }?.takeIf { it.isFile }
        val thumb = if (localImage != null && rel != m.activePages().firstOrNull()?.sourceFile) {
            // A PC render: thumbnail it (once per render).
            val t = File(d, LOCAL_THUMB)
            val stamp = File(d, LOCAL_STAMP)
            val key = "${localImage.path}|${localImage.lastModified()}|${localImage.length()}"
            if (!t.isFile || !stamp.isFile || stamp.readText() != key) {
                d.mkdirs()
                if (makeThumbnail(localImage, t)) stamp.writeText(key) else t.delete()
            }
            t.takeIf { it.isFile }
        } else {
            // No render on the PC yet: the phone/USB thumbnail, else the source photo.
            File(d, THUMB).takeIf { it.isFile }
                ?: fallbackCacheKey?.let { File(dir(it), THUMB).takeIf { f -> f.isFile } }
                ?: localImage?.let { src ->
                    val t = File(d, LOCAL_THUMB)
                    d.mkdirs()
                    if (t.isFile || makeThumbnail(src, t)) t else null
                }
        }
        return summarize(m, thumb, wc.file(LinkProtocol.MANIFEST_FILE).length())
    }

    private fun readManifest(f: File): ProjectManifest? =
        runCatching { json.decodeFromString(ProjectManifest.serializer(), f.readText()) }.getOrNull()

    companion object {
        private const val THUMB = "thumb.jpg"
        private const val STAMP = "stamp.txt"
        private const val LOCAL_THUMB = "local_thumb.jpg"
        private const val LOCAL_STAMP = "local_stamp.txt"
        private const val THUMB_HEIGHT = 256

        private fun stampOf(info: LinkProjectInfo) = "${info.updatedAt}|${info.pages}"

        /** The phone home's thumbnail: page 1's render, else its source photo. */
        fun thumbnailRel(m: ProjectManifest): String? {
            val first = m.activePages().firstOrNull() ?: return null
            return first.processed.file?.takeIf { it.isNotBlank() } ?: first.sourceFile.takeIf { it.isNotBlank() }
        }

        /** Same arithmetic as the phone's home summary (ProjectRepository.buildProjectSummaryFromManifestOnly). */
        fun summarize(m: ProjectManifest, thumbnail: File?, manifestBytes: Long): ProjectSummary {
            var active = 0
            var deleted = 0
            var sourceBytes = 0L
            var processedCount = 0
            var processedBytes = 0L
            for (page in m.pages) {
                if (page.sourceSizeBytes > 0L) {
                    sourceBytes += page.sourceSizeBytes
                    if (!page.isDeleted) active++ else deleted++
                }
                if (!page.processed.file.isNullOrBlank() || page.processed.sizeBytes > 0L) {
                    processedCount++
                    processedBytes += page.processed.sizeBytes.coerceAtLeast(0L)
                }
            }
            val outputBytes = m.exports.sumOf { it.sizeBytes.coerceAtLeast(0L) }
            return ProjectSummary(
                projectId = m.projectId,
                folderName = m.projectId,
                name = m.name,
                totalBytes = sourceBytes + processedBytes + outputBytes + manifestBytes.coerceAtLeast(0L),
                sourceCount = active + deleted,
                activeSourceCount = active,
                deletedSourceCount = deleted,
                processedCount = processedCount,
                pdfCount = m.exports.size,
                thumbnailPath = thumbnail?.absolutePath,
                updatedAt = m.updatedAt + (thumbnail?.lastModified() ?: 0L),
                hostLease = null,
            )
        }

        /** Downscales [src] to a [THUMB_HEIGHT]px-tall JPEG (subsampled decode: fast on 12 MP photos). */
        fun makeThumbnail(src: File, dst: File): Boolean = runCatching {
            val image = ImageIO.createImageInputStream(src).use { input ->
                val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return false
                try {
                    reader.input = input
                    val h = reader.getHeight(0)
                    val param = reader.defaultReadParam
                    val step = (h / (THUMB_HEIGHT * 2)).coerceAtLeast(1)
                    param.setSourceSubsampling(step, step, 0, 0)
                    reader.read(0, param)
                } finally {
                    reader.dispose()
                }
            }
            val scale = THUMB_HEIGHT.toDouble() / image.height
            val w = (image.width * scale).toInt().coerceAtLeast(1)
            val out = BufferedImage(w, THUMB_HEIGHT, BufferedImage.TYPE_INT_RGB)
            val g = out.createGraphics()
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g.drawImage(image, 0, 0, w, THUMB_HEIGHT, null)
            g.dispose()
            val tmp = File(dst.parentFile, dst.name + ".tmp")
            if (!ImageIO.write(out, "jpg", tmp)) return false
            dst.delete()
            tmp.renameTo(dst)
        }.getOrDefault(false)
    }
}
