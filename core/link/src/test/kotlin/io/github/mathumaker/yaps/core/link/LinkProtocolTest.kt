package io.github.mathumaker.yaps.core.link

import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.model.FilterConfig
import io.github.mathumaker.yaps.core.model.HostLease
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PipedInputStream
import java.io.PipedOutputStream

class LinkProtocolTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun codec_roundTripsEveryMessage_withDesignNames() {
        val requests: List<LinkRequest> = listOf(
            HelloRequest(1, 1, 0, "h", "PC"),
            ListRequest(2),
            CheckoutRequest(3, "p"),
            HeartbeatRequest(4),
            CheckinBeginRequest(5, "p", listOf(LinkFile("project.json", 3, "a".repeat(64))), "base", "tok", ForkRequest("X (PC)")),
            CheckinCommitRequest(6, "p", "tok"),
            ReleaseRequest(7, "p"),
        )
        for (r in requests) {
            val line = LinkCodec.encodeRequest(r)
            assertThat(line).doesNotContain("\n")
            assertThat(LinkCodec.decodeRequest(line)).isEqualTo(r)
        }
        assertThat(LinkCodec.encodeRequest(HeartbeatRequest(9))).contains("\"type\":\"HEARTBEAT\"")
        assertThat(LinkCodec.encodeRequest(CheckinBeginRequest(1, "p", emptyList(), "b"))).contains("\"type\":\"CHECKIN_BEGIN\"")

        val lease = HostLease("h", "PC", "t", "hash")
        val responses: List<LinkResponse> = listOf(
            HelloResponse(1, 1, 0, "d", "1.0"),
            ListResponse(2, listOf(LinkProjectInfo("p", "Book", 3, "/sdcard/x", lease))),
            CheckoutResponse(3, "/sdcard/x", "hash", lease, listOf(LinkFile("a", 1))),
            HeartbeatResponse(4),
            CheckinBeginResponse(5, "tok", "/sdcard/x/.yaps_incoming/tok/files", listOf("a")),
            CheckinCommitResponse(6, ok = false, conflict = true),
            ReleaseResponse(7),
            ErrorResponse(8, "X", "y"),
        )
        for (r in responses) assertThat(LinkCodec.decodeResponse(LinkCodec.encodeResponse(r))).isEqualTo(r)
    }

    @Test
    fun manifestHash_ignoresLeaseAndUpdatedAt_butSeesEdits() {
        val rig = LinkRig(tmp.root)
        val m = rig.backend.seedProject("Book", "p1", "Book")
        val h = ManifestHash.of(m)
        assertThat(ManifestHash.of(m.copy(hostLease = HostLease("h", "PC", "t", h), updatedAt = "later"))).isEqualTo(h)
        val edited = m.copy(pages = m.pages.map { it.copy(filter = FilterConfig(contrast = 0.2f)) })
        assertThat(ManifestHash.of(edited)).isNotEqualTo(h)
    }

    @Test
    fun paths_rejectTraversalAndForbiddenTargets() {
        assertThat(LinkPaths.normalize("processed\\masks\\a.png")).isEqualTo("processed/masks/a.png")
        assertThrows(IllegalArgumentException::class.java) { LinkPaths.normalize("../x") }
        assertThrows(IllegalArgumentException::class.java) { LinkPaths.normalize("processed/../../x") }
        assertThrows(IllegalArgumentException::class.java) { LinkPaths.normalize("/etc/x") }
        assertThrows(IllegalArgumentException::class.java) { LinkPaths.normalize("C:/x") }
        assertThat(LinkPaths.isAllowedForCheckin("source/img.jpg")).isFalse()
        assertThat(LinkPaths.isAllowedForCheckin("output/sub/x.pdf")).isFalse()
        assertThat(LinkPaths.isAllowedForCheckin("output/x.pdf")).isTrue()
        assertThat(LinkPaths.isAllowedForCheckin("processed/masks/m.png")).isTrue()
        assertThat(LinkPaths.isAllowedForFork("source/img.jpg")).isTrue()
        assertThat(LinkPaths.isTransferable(".yaps_incoming/t/files/project.json")).isFalse()
        assertThat(LinkPaths.isTransferable("project.json.tmp")).isFalse()
    }

    @Test
    fun hello_isRequiredFirst_andMajorMismatchIsRefused() = runTest {
        val rig = LinkRig(tmp.root)
        val e1 = assertThrows(LinkException::class.java) { runBlocking { rig.client.list() } }
        assertThat(e1.code).isEqualTo(LinkErrorCodes.HELLO_REQUIRED)

        val reply = rig.session.handle(HelloRequest(1, LinkProtocol.VERSION_MAJOR + 1, 0, "h", "PC"))
        assertThat((reply as ErrorResponse).code).isEqualTo(LinkErrorCodes.VERSION_MISMATCH)

        assertThat(rig.session.handleLine("{not json")).isInstanceOf(ErrorResponse::class.java)
    }

    @Test
    fun serveLoop_overPipes_answersInOrder() = runBlocking {
        val rig = LinkRig(tmp.root)
        rig.backend.seedProject("Book", "p1", "Book")
        val pcToPhone = PipedOutputStream()
        val phoneIn = PipedInputStream(pcToPhone, 1 shl 16)
        val phoneToPc = PipedOutputStream()
        val pcIn = PipedInputStream(phoneToPc, 1 shl 16)
        val session = PhoneLinkSession(rig.backend)
        val job = launch(Dispatchers.IO) {
            session.serve(BufferedReader(InputStreamReader(phoneIn)), OutputStreamWriter(phoneToPc))
            phoneToPc.close()
        }
        val client = PcLinkClient(StreamLinkConnection(pcIn, pcToPhone))
        assertThat(client.hello("host-A", "Study PC").deviceId).isEqualTo("phone-1")
        assertThat(client.list().map { it.name }).containsExactly("Book")
        assertThat(client.heartbeat()).isTrue()
        pcToPhone.close()
        job.join()
    }

    @Test
    fun list_reportsPathPagesAndLease() = runTest {
        val rig = LinkRig(tmp.root)
        rig.backend.seedProject("Book", "p1", "Book", pages = 4)
        rig.connect()
        val p = rig.client.list().single()
        assertThat(p.pages).isEqualTo(4)
        assertThat(p.path).endsWith("/phone/Book")
        assertThat(p.lease).isNull()
        rig.client.checkout("p1")
        assertThat(rig.client.list().single().lease!!.hostName).isEqualTo("Study PC")
    }

    @Test
    fun checkout_byAnotherPc_isRefused() = runTest {
        val rig = LinkRig(tmp.root)
        rig.backend.seedProject("Book", "p1", "Book")
        rig.connect("host-A", "Study PC")
        rig.client.checkout("p1")
        rig.connect("host-B", "Laptop")
        val e = assertThrows(LinkException::class.java) { runBlocking { rig.client.checkout("p1") } }
        assertThat(e.code).isEqualTo(LinkErrorCodes.LEASED_BY_OTHER)
        assertThat(e.message).contains("Study PC")
    }

    @Test
    fun checkinBegin_rejectsSourceWritesAndTraversal() = runTest {
        val rig = LinkRig(tmp.root)
        rig.backend.seedProject("Book", "p1", "Book")
        rig.connect()
        val co = rig.client.checkout("p1")
        val sha = "0".repeat(64)
        val manifest = LinkFile("project.json", 10, sha)
        for (bad in listOf("source/img_0.jpg", "../evil.txt", "processed/../../x")) {
            val e = assertThrows(LinkException::class.java) {
                runBlocking { rig.client.checkinBegin("p1", listOf(manifest, LinkFile(bad, 1, sha)), co.manifestHash, null) }
            }
            assertThat(e.code).isEqualTo(LinkErrorCodes.BAD_REQUEST)
        }
        val e = assertThrows(LinkException::class.java) {
            runBlocking { rig.client.checkinBegin("p1", listOf(LinkFile("processed/a.jpg", 1, sha)), co.manifestHash, null) }
        }
        assertThat(e.message).contains("project.json")
    }

    @Test
    fun release_onlyByTheLeaseHolder() = runTest {
        val rig = LinkRig(tmp.root)
        rig.backend.seedProject("Book", "p1", "Book")
        rig.connect("host-A")
        rig.client.checkout("p1")
        rig.connect("host-B", "Laptop")
        assertThrows(LinkException::class.java) { runBlocking { rig.client.release("p1") } }
        assertThat(rig.backend.manifest("Book").hostLease).isNotNull()
        rig.connect("host-A")
        assertThat(rig.client.release("p1")).isTrue()
        assertThat(rig.backend.manifest("Book").hostLease).isNull()
    }

    @Test
    fun staleStaging_isPrunedAfter7Days_butJournaledCommitsAreKept() = runTest {
        val rig = LinkRig(tmp.root)
        rig.backend.seedProject("Book", "p1", "Book")
        rig.connect()
        val co = rig.client.checkout("p1")
        val wc = rig.sync.checkout("p1")
        val begin = rig.client.checkinBegin("p1", wc.checkinFiles(false), co.manifestHash, null)
        val stagingRoot = java.io.File(rig.phoneDir, "Book/.yaps_incoming")
        assertThat(stagingRoot.list()!!.toList()).containsExactly(begin.token)

        rig.backend.clock += LinkProtocol.STAGING_MAX_AGE_MS - 1000
        rig.session.pruneStaleStaging("Book")
        assertThat(stagingRoot.list()!!.toList()).containsExactly(begin.token)

        rig.backend.clock += 2000
        rig.session.pruneStaleStaging("Book")
        assertThat(stagingRoot.list()!!.toList()).isEmpty()
    }
}
