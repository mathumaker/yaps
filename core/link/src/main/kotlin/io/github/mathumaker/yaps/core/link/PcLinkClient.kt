package io.github.mathumaker.yaps.core.link

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.Closeable
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.Writer

/** A line-oriented duplex channel (a TCP socket via `adb forward`, or pipes in tests). */
interface LinkConnection : Closeable {
    fun writeLine(line: String)
    fun readLine(): String?
}

class StreamLinkConnection(
    input: InputStream,
    output: OutputStream,
    private val onClose: () -> Unit = {},
) : LinkConnection {
    private val reader: BufferedReader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
    private val writer: Writer = OutputStreamWriter(output, Charsets.UTF_8)

    override fun writeLine(line: String) {
        writer.write(line)
        writer.write("\n")
        writer.flush()
    }

    override fun readLine(): String? = reader.readLine()

    override fun close() {
        runCatching { writer.close() }
        runCatching { reader.close() }
        onClose()
    }
}

/** Thrown when the connection drops mid-request (cable pulled, app killed). */
class LinkDisconnectedException(message: String) : java.io.IOException(message)

/** PC side of the control channel: typed request/response calls, one at a time. */
class PcLinkClient(private val connection: LinkConnection) : Closeable {
    private val mutex = Mutex()
    private var nextId = 1L

    var hello: HelloResponse? = null
        private set

    suspend fun hello(hostId: String, hostName: String): HelloResponse =
        call<HelloResponse> { HelloRequest(it, LinkProtocol.VERSION_MAJOR, LinkProtocol.VERSION_MINOR, hostId, hostName) }
            .also { hello = it }

    suspend fun list(): List<LinkProjectInfo> = call<ListResponse> { ListRequest(it) }.projects

    suspend fun checkout(projectId: String): CheckoutResponse = call { CheckoutRequest(it, projectId) }

    suspend fun heartbeat(): Boolean = call<HeartbeatResponse> { HeartbeatRequest(it) }.ok

    suspend fun checkinBegin(
        projectId: String,
        files: List<LinkFile>,
        baseManifestHash: String,
        token: String?,
        fork: ForkRequest? = null,
    ): CheckinBeginResponse = call { CheckinBeginRequest(it, projectId, files, baseManifestHash, token, fork) }

    suspend fun checkinCommit(projectId: String, token: String): CheckinCommitResponse =
        call { CheckinCommitRequest(it, projectId, token) }

    suspend fun release(projectId: String): Boolean = call<ReleaseResponse> { ReleaseRequest(it, projectId) }.ok

    private suspend inline fun <reified T : LinkResponse> call(crossinline build: (Long) -> LinkRequest): T =
        mutex.withLock {
            val request = build(nextId++)
            val response = withContext(Dispatchers.IO) {
                try {
                    connection.writeLine(LinkCodec.encodeRequest(request))
                    val line = connection.readLine()
                        ?: throw LinkDisconnectedException("Phone closed the link")
                    LinkCodec.decodeResponse(line)
                } catch (e: LinkDisconnectedException) {
                    throw e
                } catch (e: java.io.IOException) {
                    throw LinkDisconnectedException(e.message ?: "I/O error")
                }
            }
            if (response is ErrorResponse) throw LinkException(response.code, response.message)
            if (response.id != request.id) {
                throw LinkException(LinkErrorCodes.INTERNAL, "Reply id ${response.id} for request ${request.id}")
            }
            response as? T ?: throw LinkException(
                LinkErrorCodes.INTERNAL,
                "Unexpected reply ${response::class.simpleName} to ${request::class.simpleName}",
            )
        }

    override fun close() = connection.close()
}
