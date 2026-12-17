package io.github.mathumaker.yaps.core.link

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LinkPathsSecurityTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun isSafeId_rejectsTraversalSeparatorsAndReservedNames() {
        for (bad in listOf("", " ", ".", "..", "../etc", "a/b", "a\\b", "C:", "bad\u0000id", "CON", "nul.txt", "COM1")) {
            assertThat(LinkPaths.isSafeId(bad)).isFalse()
            assertThrows(IllegalArgumentException::class.java) {
                LinkPaths.resolveSafeChild(tmp.root, bad)
            }
        }
        assertThat(LinkPaths.isSafeId("proj_01-abc")).isTrue()
        assertThat(LinkPaths.isSafeId("2026-12-17_Scan")).isTrue()
        val resolved = LinkPaths.resolveSafeChild(tmp.root, "proj_01")
        assertThat(resolved.parentFile).isEqualTo(tmp.root.toPath().toAbsolutePath().normalize().toFile())
    }

    @Test
    fun normalize_rejectsNullAndReservedSegments() {
        assertThrows(IllegalArgumentException::class.java) { LinkPaths.normalize("source/a\u0000.jpg") }
        assertThrows(IllegalArgumentException::class.java) { LinkPaths.normalize("source/CON.jpg") }
        assertThrows(IllegalArgumentException::class.java) { LinkPaths.normalize("../secret") }
        assertThat(LinkPaths.normalize("processed/masks/mask_p1.png")).isEqualTo("processed/masks/mask_p1.png")
    }

    @Test
    fun fileSystemEndpoint_rejectsDotAndNestedFolderNames() = runBlocking {
        val root = File(tmp.root, "usb").apply { mkdirs() }
        val sentinel = File(root, "keep.txt").apply { writeText("safe") }
        val ep = FileSystemScanEndpoint(root)
        assertThrows(IllegalArgumentException::class.java) { runBlocking { ep.deleteProjectFolder(".") } }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { ep.deleteProjectFolder("..") } }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { ep.deleteProjectFolder("a/b") } }
        assertThat(sentinel.exists()).isTrue()
    }
}
