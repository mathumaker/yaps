package io.github.mathumaker.yaps.core.storage

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.FileNotFoundException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MasterFolderBridgeSafTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var rootDir: File
    private lateinit var provider: FakeSafContentProvider
    private lateinit var bridge: MasterFolderBridge
    private lateinit var masterUri: String

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        rootDir = tempFolder.newFolder("SafRoot")
        val info = ProviderInfo().apply {
            authority = AUTHORITY
            exported = true
            grantUriPermissions = true
        }
        provider = Robolectric.buildContentProvider(FakeSafContentProvider::class.java)
            .create(info)
            .get()
        provider.baseDir = rootDir
        ShadowContentResolver.registerProviderInternal(AUTHORITY, provider)
        bridge = MasterFolderBridge(context)
        masterUri = DocumentsContract.buildTreeDocumentUri(AUTHORITY, ROOT_DOC_ID).toString()
        assertThat(bridge.isAccessible(masterUri)).isTrue()
    }

    @Test
    fun safWriteFileWithAssumeNewFile_andResolveReadableFile_avoidDirectoryScans() {
        val scanDir = File(rootDir, "Scan_100").apply { mkdirs() }
        val sourceDir = File(scanDir, "source").apply { mkdirs() }
        // Seed 120 existing files in source/
        for (i in 1..120) {
            File(sourceDir, "img_${i.toString().padStart(4, '0')}.jpg").writeBytes(byteArrayOf(1, 2, 3))
        }

        // Prime directory cache once (simulating project creation / initial folder resolution)
        bridge.ensureProjectSubdirs(masterUri, "Scan_100")
        provider.resetCounters()

        val payload = File(tempFolder.root, "new_shot.jpg").apply {
            writeBytes(ByteArray(4096) { (it % 127).toByte() })
        }

        val written = bridge.writeFile(
            masterUri = masterUri,
            projectId = "proj_saf",
            folderName = "Scan_100",
            relativePath = "source/img_0121_abc.jpg",
            mimeType = "image/jpeg",
            sourceFile = payload,
            assumeNewFile = true,
        )
        assertThat(written).isEqualTo(4096L)
        // Creating the file directly via DocumentsContract.createDocument never lists the 120 siblings
        assertThat(provider.childQueryCount).isEqualTo(0)
        assertThat(provider.createCount).isEqualTo(1)

        // Immediately reading back via resolveReadableFile hits freshWorkCacheMeta with 0 SAF queries
        val resolved = bridge.resolveReadableFile(
            masterUri = masterUri,
            projectId = "proj_saf",
            folderName = "Scan_100",
            relativePath = "source/img_0121_abc.jpg",
        )
        assertThat(resolved).isNotNull()
        assertThat(resolved!!.length()).isEqualTo(4096L)
        assertThat(provider.childQueryCount).isEqualTo(0)
        assertThat(provider.openReadCount).isEqualTo(0)
        assertThat(File(sourceDir, "img_0121_abc.jpg").length()).isEqualTo(4096L)
    }

    @Test
    fun safWriteBytesAtomic_writesPayloadOnceViaDeleteAndRename_andFallsBackCleanly() {
        File(rootDir, "Scan_Atomic").mkdirs()
        bridge.ensureProjectSubdirs(masterUri, "Scan_Atomic")
        provider.resetCounters()

        val v1 = """{"v":1}""".toByteArray()
        val v2 = """{"v":2}""".toByteArray()
        val v3 = """{"v":3}""".toByteArray()

        // First write (new file): 1 cold directory check + 1 write + 1 rename
        val stat1 = bridge.writeBytesAtomicWithStat(masterUri, "Scan_Atomic", "project.json", "application/json", v1)
        assertThat(stat1.bytesWritten).isEqualTo(v1.size.toLong())
        assertThat(provider.openWriteCount).isEqualTo(1)
        assertThat(bridge.readBytes(masterUri, "Scan_Atomic", "project.json")).isEqualTo(v1)

        // Second write (cached docId): 0 directory scans, 1 payload write, delete+rename
        provider.resetCounters()
        val stat2 = bridge.writeBytesAtomicWithStat(masterUri, "Scan_Atomic", "project.json", "application/json", v2)
        assertThat(stat2.bytesWritten).isEqualTo(v2.size.toLong())
        assertThat(provider.childQueryCount).isEqualTo(0)
        assertThat(provider.openWriteCount).isEqualTo(1)
        assertThat(provider.deleteCount).isEqualTo(1)
        assertThat(provider.renameCount).isEqualTo(1)
        assertThat(bridge.readBytes(masterUri, "Scan_Atomic", "project.json")).isEqualTo(v2)

        // Fallback when provider does not support renameDocument
        provider.allowRename = false
        provider.resetCounters()
        val stat3 = bridge.writeBytesAtomicWithStat(masterUri, "Scan_Atomic", "project.json", "application/json", v3)
        assertThat(stat3.bytesWritten).isEqualTo(v3.size.toLong())
        assertThat(bridge.readBytes(masterUri, "Scan_Atomic", "project.json")).isEqualTo(v3)
        assertThat(File(File(rootDir, "Scan_Atomic"), "project.json.tmp").exists()).isFalse()
    }

    class FakeSafContentProvider : ContentProvider() {
        lateinit var baseDir: File
        var allowRename: Boolean = true
        var childQueryCount: Int = 0
        var createCount: Int = 0
        var deleteCount: Int = 0
        var renameCount: Int = 0
        var openWriteCount: Int = 0
        var openReadCount: Int = 0

        fun resetCounters() {
            childQueryCount = 0
            createCount = 0
            deleteCount = 0
            renameCount = 0
            openWriteCount = 0
            openReadCount = 0
        }

        override fun onCreate(): Boolean = true

        private fun fileForDocId(docId: String): File {
            if (docId == ROOT_DOC_ID) return baseDir
            val rel = docId.removePrefix("$ROOT_DOC_ID/")
            return File(baseDir, rel)
        }

        private fun docIdForFile(file: File): String {
            val basePath = baseDir.canonicalPath
            val filePath = file.canonicalPath
            if (filePath == basePath) return ROOT_DOC_ID
            val rel = filePath.removePrefix(basePath).trimStart(File.separatorChar, '/').replace('\\', '/')
            return "$ROOT_DOC_ID/$rel"
        }

        private fun addRow(cursor: MatrixCursor, file: File) {
            val mime = if (file.isDirectory) Document.MIME_TYPE_DIR else "application/octet-stream"
            val flags = Document.FLAG_SUPPORTS_WRITE or
                Document.FLAG_SUPPORTS_DELETE or
                Document.FLAG_SUPPORTS_RENAME or
                if (file.isDirectory) Document.FLAG_DIR_SUPPORTS_CREATE else 0
            cursor.newRow().apply {
                add(Document.COLUMN_DOCUMENT_ID, docIdForFile(file))
                add(Document.COLUMN_DISPLAY_NAME, if (file == baseDir) "Root" else file.name)
                add(Document.COLUMN_MIME_TYPE, mime)
                add(Document.COLUMN_SIZE, if (file.isFile) file.length() else 0L)
                add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
                add(Document.COLUMN_FLAGS, flags)
            }
        }

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            val cols = projection ?: DEFAULT_DOC_PROJECTION
            val cursor = MatrixCursor(cols)
            val segments = uri.pathSegments
            val docId = DocumentsContract.getDocumentId(uri)
            val file = fileForDocId(docId)
            if (segments.lastOrNull() == "children") {
                childQueryCount++
                file.listFiles()?.forEach { child -> addRow(cursor, child) }
            } else if (file.exists()) {
                addRow(cursor, file)
            }
            return cursor
        }

        override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
            @Suppress("DEPRECATION")
            val targetUri: Uri? = extras?.getParcelable("uri")
            val treeUri = targetUri ?: DocumentsContract.buildTreeDocumentUri(AUTHORITY, ROOT_DOC_ID)
            return when (method) {
                "android:createDocument" -> {
                    createCount++
                    val parentDocId = DocumentsContract.getDocumentId(targetUri!!)
                    val mimeType = extras.getString(Document.COLUMN_MIME_TYPE) ?: "application/octet-stream"
                    val displayName = extras.getString(Document.COLUMN_DISPLAY_NAME)!!
                    val parent = fileForDocId(parentDocId)
                    val created = File(parent, displayName)
                    if (mimeType == Document.MIME_TYPE_DIR) {
                        created.mkdirs()
                    } else {
                        created.parentFile?.mkdirs()
                        created.createNewFile()
                    }
                    val outUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docIdForFile(created))
                    Bundle().apply { putParcelable("uri", outUri) }
                }
                "android:deleteDocument" -> {
                    deleteCount++
                    val docId = DocumentsContract.getDocumentId(targetUri!!)
                    val file = fileForDocId(docId)
                    if (!file.deleteRecursively()) {
                        throw FileNotFoundException("Unable to delete $docId")
                    }
                    Bundle()
                }
                "android:renameDocument" -> {
                    renameCount++
                    if (!allowRename) return null
                    val docId = DocumentsContract.getDocumentId(targetUri!!)
                    val newName = extras.getString(Document.COLUMN_DISPLAY_NAME)!!
                    val src = fileForDocId(docId)
                    val dst = File(src.parentFile, newName)
                    if (!src.renameTo(dst)) return null
                    val outUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docIdForFile(dst))
                    Bundle().apply { putParcelable("uri", outUri) }
                }
                else -> super.call(method, arg, extras)
            }
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val docId = DocumentsContract.getDocumentId(uri)
            val file = fileForDocId(docId)
            if (mode.contains("w")) openWriteCount++ else openReadCount++
            val pfdMode = ParcelFileDescriptor.parseMode(mode)
            return ParcelFileDescriptor.open(file, pfdMode)
        }

        override fun getType(uri: Uri): String? {
            val docId = DocumentsContract.getDocumentId(uri)
            val file = fileForDocId(docId)
            return if (file.isDirectory) Document.MIME_TYPE_DIR else "application/octet-stream"
        }

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }

    companion object {
        private const val AUTHORITY = "io.github.mathumaker.yaps.test.saf"
        private const val ROOT_DOC_ID = "primary:YAPS"
        private val DEFAULT_DOC_PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
        )
    }
}
