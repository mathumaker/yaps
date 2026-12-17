package io.github.mathumaker.yaps.core.link

import io.github.mathumaker.yaps.core.model.HostLease
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * YAPS PC Link control protocol.
 *
 * Transport: one JSON object per line over `adb forward tcp:<port> localabstract:yaps-link`.
 * The PC sends a [LinkRequest], the phone answers with exactly one [LinkResponse] carrying the
 * same [LinkRequest.id]. Bulk files never travel over this channel: they move with
 * `adb pull` / `adb push`, and this channel only negotiates paths, hashes and the lease.
 */
object LinkProtocol {
    /** Name of the phone's abstract UNIX socket. */
    const val SOCKET_NAME = "yaps-link"

    /** Bumped on incompatible changes; a peer with a different major is refused at HELLO. */
    const val VERSION_MAJOR = 1
    const val VERSION_MINOR = 0

    const val HEARTBEAT_INTERVAL_MS = 5_000L

    /** Staging root inside a scan folder: `<scan>/.yaps_incoming/<token>/`. */
    const val INCOMING_DIR = ".yaps_incoming"
    const val STAGING_FILES_DIR = "files"
    const val STAGING_META_FILE = "staging.json"
    const val STAGING_COMMIT_FILE = "commit.json"

    /** Stale staging dirs (abandoned check-ins) are deleted after this long. */
    const val STAGING_MAX_AGE_MS = 7L * 24L * 60L * 60L * 1000L

    const val MANIFEST_FILE = "project.json"
    const val SOURCE_DIR = "source"
    const val PROCESSED_DIR = "processed"
    const val OUTPUT_DIR = "output"
}

@Serializable
data class LinkFile(
    /** Path relative to the scan folder, always with `/` separators. */
    val rel: String,
    val size: Long,
    /** Lowercase hex SHA-256; empty when the sender did not hash the file (checkout listings). */
    val sha256: String = "",
)

@Serializable
data class LinkProjectInfo(
    val projectId: String,
    val name: String,
    val pages: Int,
    /** Absolute filesystem path of the scan folder on the phone (what `adb pull` reads). */
    val path: String?,
    val lease: HostLease? = null,
    val updatedAt: String = "",
)

@Serializable
data class ForkRequest(
    /** Display name of the new scan created on the phone, e.g. "Book (PC)". */
    val name: String,
)

// ---------------------------------------------------------------------------------------------
// Requests (PC -> phone)
// ---------------------------------------------------------------------------------------------

@Serializable
sealed interface LinkRequest {
    val id: Long
}

@Serializable
@SerialName("HELLO")
data class HelloRequest(
    override val id: Long,
    val v: Int,
    val minor: Int = 0,
    val hostId: String,
    val hostName: String,
) : LinkRequest

@Serializable
@SerialName("LIST")
data class ListRequest(override val id: Long) : LinkRequest

@Serializable
@SerialName("CHECKOUT")
data class CheckoutRequest(override val id: Long, val projectId: String) : LinkRequest

@Serializable
@SerialName("HEARTBEAT")
data class HeartbeatRequest(override val id: Long) : LinkRequest

/**
 * Opens (or resumes, when [token] names an existing staging dir of the same project) a check-in.
 * [files] is the full set the PC will push; the phone answers with the ones it already holds
 * with the same size and SHA-256 so an interrupted push resumes instead of restarting.
 * When [fork] is set the check-in becomes a NEW scan on the phone and may include `source/`.
 */
@Serializable
@SerialName("CHECKIN_BEGIN")
data class CheckinBeginRequest(
    override val id: Long,
    val projectId: String,
    val files: List<LinkFile>,
    val baseManifestHash: String,
    val token: String? = null,
    val fork: ForkRequest? = null,
) : LinkRequest

@Serializable
@SerialName("CHECKIN_COMMIT")
data class CheckinCommitRequest(
    override val id: Long,
    val projectId: String,
    val token: String,
) : LinkRequest

@Serializable
@SerialName("RELEASE")
data class ReleaseRequest(override val id: Long, val projectId: String) : LinkRequest

// ---------------------------------------------------------------------------------------------
// Responses (phone -> PC)
// ---------------------------------------------------------------------------------------------

@Serializable
sealed interface LinkResponse {
    val id: Long
}

@Serializable
@SerialName("HELLO_OK")
data class HelloResponse(
    override val id: Long,
    val v: Int,
    val minor: Int,
    val deviceId: String,
    val appVersion: String,
) : LinkResponse

@Serializable
@SerialName("LIST_OK")
data class ListResponse(override val id: Long, val projects: List<LinkProjectInfo>) : LinkResponse

@Serializable
@SerialName("CHECKOUT_OK")
data class CheckoutResponse(
    override val id: Long,
    val path: String,
    val manifestHash: String,
    val lease: HostLease,
    /** Every file of the scan folder (sizes only) so the PC can resume a cut `adb pull`. */
    val files: List<LinkFile>,
) : LinkResponse

@Serializable
@SerialName("HEARTBEAT_OK")
data class HeartbeatResponse(override val id: Long, val ok: Boolean = true) : LinkResponse

@Serializable
@SerialName("CHECKIN_BEGIN_OK")
data class CheckinBeginResponse(
    override val id: Long,
    val token: String,
    /** Absolute phone path the PC pushes into: `<stagingDir>/<rel>`. */
    val stagingDir: String,
    /** Files already staged with matching size and SHA-256: the PC skips these. */
    val have: List<String>,
) : LinkResponse

@Serializable
@SerialName("CHECKIN_COMMIT_OK")
data class CheckinCommitResponse(
    override val id: Long,
    val ok: Boolean,
    /** True when the phone copy changed since checkout: nothing was written; fork instead. */
    val conflict: Boolean = false,
    /** Staged files that are missing or whose SHA-256 does not match (push them again). */
    val missing: List<String> = emptyList(),
    /** Project id the check-in landed in (the new scan for a fork). */
    val projectId: String? = null,
) : LinkResponse

@Serializable
@SerialName("RELEASE_OK")
data class ReleaseResponse(override val id: Long, val ok: Boolean = true) : LinkResponse

@Serializable
@SerialName("ERROR")
data class ErrorResponse(
    override val id: Long,
    val code: String,
    val message: String,
) : LinkResponse

object LinkErrorCodes {
    const val VERSION_MISMATCH = "VERSION_MISMATCH"
    const val HELLO_REQUIRED = "HELLO_REQUIRED"
    const val NOT_FOUND = "NOT_FOUND"
    const val LEASED_BY_OTHER = "LEASED_BY_OTHER"
    const val NOT_LEASED = "NOT_LEASED"
    const val BAD_REQUEST = "BAD_REQUEST"
    const val NO_PATH = "NO_PATH"
    const val INTERNAL = "INTERNAL"
}

class LinkException(val code: String, message: String) : Exception("$code: $message")
