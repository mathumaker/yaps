package io.github.mathumaker.yaps.core.link

import io.github.mathumaker.yaps.core.model.ProjectManifest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import java.security.MessageDigest

/** JSON-lines codec for [LinkRequest] / [LinkResponse]. */
object LinkCodec {
    @OptIn(ExperimentalSerializationApi::class)
    val json: Json = Json {
        classDiscriminator = "type"
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    fun encodeRequest(request: LinkRequest): String =
        json.encodeToString(LinkRequest.serializer(), request)

    fun decodeRequest(line: String): LinkRequest =
        json.decodeFromString(LinkRequest.serializer(), line)

    fun encodeResponse(response: LinkResponse): String =
        json.encodeToString(LinkResponse.serializer(), response)

    fun decodeResponse(line: String): LinkResponse =
        json.decodeFromString(LinkResponse.serializer(), line)
}

/**
 * Content hash of a manifest used to detect "the phone copy changed since checkout".
 * The lease itself and `updatedAt` are excluded, so taking or clearing a lease (or a no-op
 * rewrite) never counts as an edit, while any page / filter / crop / export change does.
 */
object ManifestHash {
    @OptIn(ExperimentalSerializationApi::class)
    private val canonicalJson = Json {
        encodeDefaults = true
        explicitNulls = true
        prettyPrint = false
    }

    fun of(manifest: ProjectManifest): String {
        val canonical = manifest.copy(hostLease = null, updatedAt = "")
        val bytes = canonicalJson.encodeToString(ProjectManifest.serializer(), canonical)
            .toByteArray(Charsets.UTF_8)
        return Sha256.hex(bytes)
    }
}

object Sha256 {
    fun hex(bytes: ByteArray): String = toHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun hex(input: java.io.InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(256 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
        return toHex(md.digest())
    }

    private fun toHex(digest: ByteArray): String {
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xff
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
        }
        return sb.toString()
    }

    private val HEX = "0123456789abcdef".toCharArray()
}

/** Validation for identifiers and relative paths received from the other side (no escapes). */
object LinkPaths {
    private val WINDOWS_RESERVED = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
    )

    private fun isWindowsReserved(segment: String): Boolean {
        val base = segment.substringBefore('.').trimEnd(' ').uppercase()
        return base in WINDOWS_RESERVED
    }

    /** True when [id] is a safe single path segment (no separators, `.`, `..`, NUL, `:`, or reserved names). */
    fun isSafeId(id: String): Boolean {
        if (id.isBlank() || id.length > 180) return false
        if (id == "." || id == "..") return false
        if (id.any { it == '/' || it == '\\' || it == ':' || it == '\u0000' || it.code < 0x20 }) return false
        if (isWindowsReserved(id)) return false
        return true
    }

    fun requireSafeId(id: String, label: String = "identifier"): String {
        require(isSafeId(id)) { "Unsafe $label: $id" }
        return id
    }

    /** Resolves a safe single-segment [id] directly under [parent], verifying no path escape. */
    fun resolveSafeChild(parent: java.io.File, id: String, label: String = "identifier"): java.io.File {
        requireSafeId(id, label)
        val rootPath = parent.toPath().toAbsolutePath().normalize()
        val childPath = rootPath.resolve(id).normalize()
        require(childPath.parent == rootPath) { "Path escape in $label: $id" }
        return childPath.toFile()
    }

    fun normalize(rel: String): String {
        val unified = rel.replace('\\', '/').trim()
        require(unified.isNotEmpty()) { "empty path" }
        require(!unified.contains('\u0000')) { "null byte in path" }
        require(!unified.startsWith("/")) { "absolute path: $rel" }
        require(!unified.contains(':')) { "drive or scheme in path: $rel" }
        val parts = unified.split('/').filter { it.isNotEmpty() && it != "." }
        require(parts.isNotEmpty()) { "empty path" }
        require(parts.none { it == ".." || isWindowsReserved(it) }) { "unsafe segment in path: $rel" }
        return parts.joinToString("/")
    }

    /** Files the PC may write back into an existing scan (`source/` is read-only for the PC). */
    fun isAllowedForCheckin(rel: String): Boolean =
        rel == LinkProtocol.MANIFEST_FILE ||
            rel.startsWith("${LinkProtocol.PROCESSED_DIR}/") ||
            (rel.startsWith("${LinkProtocol.OUTPUT_DIR}/") && rel.endsWith(".pdf", ignoreCase = true) &&
                rel.count { it == '/' } == 1)

    /** A fork is a complete new scan, so it additionally carries the source images. */
    fun isAllowedForFork(rel: String): Boolean =
        isAllowedForCheckin(rel) || rel.startsWith("${LinkProtocol.SOURCE_DIR}/")

    /** Files a checkout lists / pulls: everything except link staging, caches and temp files. */
    fun isTransferable(rel: String): Boolean {
        val first = rel.substringBefore('/')
        if (first == LinkProtocol.INCOMING_DIR || first == ".export_cache") return false
        val name = rel.substringAfterLast('/')
        if (name.endsWith(".tmp") || name.contains(".tmp.")) return false
        return true
    }
}
