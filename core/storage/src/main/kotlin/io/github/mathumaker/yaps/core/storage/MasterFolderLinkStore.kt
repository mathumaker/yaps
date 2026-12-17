package io.github.mathumaker.yaps.core.storage

import io.github.mathumaker.yaps.core.link.LinkFile
import io.github.mathumaker.yaps.core.link.LinkFileStore
import io.github.mathumaker.yaps.core.link.Sha256
import java.io.IOException

/** PC Link file operations over the user's master folder (SAF tree or plain directory). */
class MasterFolderLinkStore(
    private val bridge: MasterFolderBridge,
    private val masterUri: () -> String?,
) : LinkFileStore {

    private fun uri(): String = masterUri() ?: throw IOException("Master folder is not configured")

    override fun listFiles(folder: String, relDir: String): List<LinkFile> =
        bridge.listFiles(uri(), folder, relDir, recursive = true)
            .filter { !it.isDirectory }
            .map { LinkFile(rel = MasterFolderBridge.normalizeRelativePath(it.relativePath), size = it.sizeBytes) }
            .sortedBy { it.rel }

    override fun listDirs(folder: String, relDir: String): List<String> =
        bridge.listFiles(uri(), folder, relDir, recursive = false).filter { it.isDirectory }.map { it.name }

    override fun size(folder: String, rel: String): Long {
        val u = uri()
        if (!bridge.exists(u, folder, rel)) return -1L
        return bridge.fileSize(u, folder, rel)
    }

    override fun sha256(folder: String, rel: String): String? =
        bridge.openInputStream(uri(), folder, rel)?.use { Sha256.hex(it) }

    override fun sha256All(folder: String, rels: List<String>): Map<String, String?> {
        val out = HashMap<String, String?>(rels.size)
        bridge.openEach(uri(), folder, rels) { rel, input -> out[rel] = input?.use { Sha256.hex(it) } }
        return out
    }

    override fun readBytes(folder: String, rel: String): ByteArray? =
        if (bridge.exists(uri(), folder, rel)) bridge.readBytes(uri(), folder, rel) else null

    override fun writeBytes(folder: String, rel: String, bytes: ByteArray) {
        bridge.writeBytesAtomic(uri(), folder, rel, MasterFolderBridge.guessMimeTypeFromName(rel), bytes)
    }

    override fun move(fromFolder: String, fromRel: String, toFolder: String, toRel: String) {
        bridge.moveFile(uri(), fromFolder, fromRel, toFolder, toRel)
    }

    override fun moveAll(fromFolder: String, moves: List<Pair<String, String>>, toFolder: String) {
        bridge.moveFiles(uri(), fromFolder, moves, toFolder)
    }

    override fun deleteTree(folder: String, rel: String) {
        bridge.deleteDirectory(uri(), folder, rel)
    }

    override fun absolutePath(folder: String, rel: String): String? =
        bridge.resolveAbsolutePath(uri(), folder, rel)
}
