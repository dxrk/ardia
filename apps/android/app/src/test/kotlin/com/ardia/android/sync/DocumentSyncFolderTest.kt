package com.ardia.android.sync

import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import com.ardia.mobile.SyncFolderException
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DocumentSyncFolderTest {
    private val device = Files.createTempDirectory("uploading-folder").toFile()
    private val sealed = ByteArray(3000) { (it * 7).toByte() }

    @After
    fun removeFiles() {
        device.deleteRecursively()
    }

    private fun folder(authority: String, cloud: UploadingFolder.Cloud): DocumentSyncFolder {
        val info = ProviderInfo().apply {
            this.authority = authority
            exported = true
            grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        }
        Robolectric.buildContentProvider(UploadingFolder::class.java).create(info).get().cloud = cloud
        val tree = DocumentsContract.buildTreeDocumentUri(authority, UploadingFolder.ROOT).toString()
        return DocumentSyncFolder(RuntimeEnvironment.getApplication().contentResolver, SyncFolderPlace(tree, null, "Sync"), pause = {})
    }

    private fun cloud(notedAfter: Int, uploadedAfter: Int, sizes: Boolean = true) =
        UploadingFolder.Cloud(File(device, "$notedAfter-$uploadedAfter-$sizes").apply { mkdirs() }, notedAfter, uploadedAfter, sizes)

    @Test
    fun aFolderThatUploadsLaterEndsUpWithTheWholeFileWheneverItGetsToIt() {
        var succeeded = 0
        for (notedAfter in 1..9) {
            for (uploadedAfter in notedAfter..12) {
                val case = "noted after $notedAfter calls, uploaded after $uploadedAfter"
                val cloud = cloud(notedAfter, uploadedAfter)
                val folder = folder(NEXTCLOUD, cloud)
                val written = runCatching { folder.write("scope.nns", sealed) }
                if (written.isFailure) assertTrue(case, cloud.server.isEmpty())
                cloud.finish()
                if (written.isSuccess) {
                    succeeded++
                    assertEquals(case, setOf("scope.nns"), cloud.server.keys)
                } else {
                    assertTrue(case, written.exceptionOrNull() is SyncFolderException.Unavailable)
                    assertTrue(case, cloud.server.keys.all { it == "scope.nns" })
                }
                for (bytes in cloud.server.values) assertArrayEquals(case, sealed, bytes)
                assertEquals(case, notedAfter <= 5, written.isSuccess)
                assertFalse(case, cloud.readTooEarly)
            }
        }
        assertTrue(succeeded > 0)
    }

    @Test
    fun aWriteThatIsStoppedAnywhereLeavesNoUnfinishedFile() {
        var stopped = 0
        for (directlyOnThePhone in listOf(false, true)) {
            for (at in 1..24) {
                val case = "on the phone $directlyOnThePhone, stopped at call $at"
                val cloud = if (directlyOnThePhone) cloud(notedAfter = 0, uploadedAfter = 0) else cloud(notedAfter = 2, uploadedAfter = 7)
                val folder = folder(if (directlyOnThePhone) DocumentSyncFolder.DEVICE_STORAGE else NEXTCLOUD, cloud)
                cloud.onCall = { if (it == at) folder.cancelAll() }
                val written = runCatching { folder.write("scope.nns", sealed) }
                if (written.isFailure) {
                    stopped++
                    assertTrue(case, written.exceptionOrNull() is SyncFolderException.TimedOut)
                }
                cloud.finish()
                val until = System.nanoTime() + 10_000_000_000
                while (!cloud.isWhole(sealed) && System.nanoTime() < until) Thread.sleep(5)
                assertTrue(case, cloud.isWhole(sealed))
                assertFalse(case, cloud.removedDuringUpload)
                cloud.device.listFiles()?.forEach { it.delete() }
            }
        }
        assertTrue(stopped > 10)
    }

    @Test
    fun aFileThatIsThereAlreadyIsKeptInAFolderThatUploadsLater() {
        val cloud = cloud(notedAfter = 2, uploadedAfter = 4)
        val folder = folder(NEXTCLOUD, cloud)
        folder.write("scope.nns", sealed)
        cloud.finish()
        assertThrows(SyncFolderException.Exists::class.java) { folder.write("scope.nns", sealed.reversedArray()) }
        cloud.finish()
        assertEquals(setOf("scope.nns"), cloud.server.keys)
        assertArrayEquals(sealed, folder.read("scope.nns", 1_000_000uL))
    }

    @Test
    fun aFolderThatDoesNotSaySizesIsReadBack() {
        val cloud = cloud(notedAfter = 1, uploadedAfter = 1, sizes = false)
        folder(NEXTCLOUD, cloud).write("scope.nns", sealed)
        cloud.finish()
        assertArrayEquals(sealed, cloud.server["scope.nns"])
    }

    @Test
    fun aFolderThatSaysAnotherSizeIsReadBackAfterTheWait() {
        val cloud = cloud(notedAfter = 1, uploadedAfter = 1).apply { overhead = 28 }
        folder(NEXTCLOUD, cloud).write("scope.nns", sealed)
        cloud.finish()
        assertArrayEquals(sealed, cloud.server["scope.nns"])
    }

    @Test
    fun aFolderOnThePhoneNeverShowsAHalfWrittenFileUnderItsName() {
        val cloud = cloud(notedAfter = 0, uploadedAfter = 0)
        folder(DocumentSyncFolder.DEVICE_STORAGE, cloud).write("scope.nns", sealed)
        assertEquals(setOf("scope.nns"), cloud.server.keys)
        assertArrayEquals(sealed, cloud.server["scope.nns"])
        assertTrue(cloud.opened.isNotEmpty() && cloud.opened.none { it == "scope.nns" })
    }

    @Test
    fun aRefusedWriteIsReported() {
        val cloud = cloud(notedAfter = 1, uploadedAfter = 1).apply { refuses = true }
        val folder = folder(NEXTCLOUD, cloud)
        assertThrows(SyncFolderException.Unavailable::class.java) { folder.write("scope.nns", sealed) }
    }

    companion object {
        const val NEXTCLOUD = "org.nextcloud.documents"
    }
}

class UploadingFolder : DocumentsProvider() {
    lateinit var cloud: Cloud

    class Cloud(val device: File, val notedAfter: Int, val uploadedAfter: Int, val sizes: Boolean) {
        val server = LinkedHashMap<String, ByteArray>()
        val opened = ArrayList<String>()
        var refuses = false
        var overhead = 0L
        var readTooEarly = false
        var removedDuringUpload = false
        var onCall: (Int) -> Unit = {}
        private val calls = AtomicInteger()
        val names = LinkedHashMap<String, String>()
        val lengths = HashMap<String, Long>()
        val kept = HashMap<String, File>()
        private var next = 100
        private var writing: Writing? = null

        private class Writing(val id: String, val name: String, val file: File, var calls: Int = 0, var noted: Boolean = false)

        fun local(name: String) = File(device, name)

        fun call() {
            onCall(calls.incrementAndGet())
            advance()
        }

        @Synchronized
        fun isWhole(bytes: ByteArray) = server.values.all { it.contentEquals(bytes) }

        @Synchronized
        private fun advance() {
            val current = writing ?: return
            if (current.calls >= notedAfter) note(current)
            if (current.calls >= uploadedAfter) upload(current)
            current.calls++
        }

        @Synchronized
        fun finish() {
            val current = writing ?: return
            note(current)
            upload(current)
        }

        private fun note(current: Writing) {
            if (current.noted) return
            current.noted = true
            if (current.id !in names) return
            lengths[current.id] = current.file.length()
            kept[current.id] = current.file
        }

        private fun upload(current: Writing) {
            writing = null
            if (!current.file.exists()) return
            server[current.name] = current.file.readBytes()
            current.file.delete()
            kept.remove(current.id)
        }

        @Synchronized
        fun create(name: String): String {
            val id = "account/${next++}"
            names[id] = name
            lengths[id] = 0
            server[name] = ByteArray(0)
            return id
        }

        @Synchronized
        fun openToWrite(id: String): File {
            finish()
            val name = names.getValue(id)
            opened += name
            return local(name).also { writing = Writing(id, name, it) }
        }

        @Synchronized
        fun openToRead(id: String): File {
            if (writing?.let { it.id == id && !it.noted } == true) readTooEarly = true
            kept[id]?.takeIf { it.exists() }?.let { return it }
            val name = names.getValue(id)
            val bytes = server[name] ?: throw FileNotFoundException(name)
            return local(name).also {
                it.writeBytes(bytes)
                kept[id] = it
                lengths[id] = bytes.size.toLong()
            }
        }

        @Synchronized
        fun rename(id: String, name: String) {
            val old = names.getValue(id)
            server[name] = server.remove(old) ?: throw FileNotFoundException(old)
            names[id] = name
            kept[id]?.takeIf { it.exists() }?.let {
                it.renameTo(local(name))
                kept[id] = local(name)
            }
        }

        @Synchronized
        fun delete(id: String) {
            if (writing?.let { it.id == id && it.noted } == true) removedDuringUpload = true
            server.remove(names.remove(id) ?: throw FileNotFoundException(id))
            kept.remove(id)?.delete()
        }
    }

    override fun onCreate() = true

    override fun queryRoots(projection: Array<String>?): Cursor = MatrixCursor(projection ?: arrayOf())

    override fun isChildDocument(parentDocumentId: String, documentId: String) = parentDocumentId == ROOT

    private fun row(cursor: MatrixCursor, id: String) {
        val name = if (id == ROOT) "Sync" else cloud.names[id] ?: throw FileNotFoundException(id)
        cursor.newRow()
            .add(Document.COLUMN_DOCUMENT_ID, id)
            .add(Document.COLUMN_DISPLAY_NAME, name)
            .add(Document.COLUMN_MIME_TYPE, if (id == ROOT) Document.MIME_TYPE_DIR else "application/octet-stream")
            .add(Document.COLUMN_SIZE, if (cloud.sizes) (cloud.lengths[id] ?: 0L) + cloud.overhead else null)
            .add(Document.COLUMN_LAST_MODIFIED, null)
            .add(Document.COLUMN_FLAGS, Document.FLAG_SUPPORTS_RENAME or Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE)
    }

    override fun queryDocument(documentId: String, projection: Array<String>?): Cursor {
        cloud.call()
        return MatrixCursor(checkNotNull(projection)).also { row(it, documentId) }
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<String>?, sortOrder: String?): Cursor {
        cloud.call()
        return MatrixCursor(checkNotNull(projection)).also { cursor -> cloud.names.keys.forEach { row(cursor, it) } }
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String? {
        cloud.call()
        return if (cloud.refuses) null else cloud.create(displayName)
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        cloud.call()
        if (documentId !in cloud.names) throw FileNotFoundException(documentId)
        return if (mode == "r") {
            ParcelFileDescriptor.open(cloud.openToRead(documentId), ParcelFileDescriptor.MODE_READ_ONLY)
        } else {
            ParcelFileDescriptor.open(cloud.openToWrite(documentId), ParcelFileDescriptor.parseMode(mode))
        }
    }

    override fun renameDocument(documentId: String, displayName: String): String? {
        cloud.call()
        cloud.rename(documentId, displayName)
        return null
    }

    override fun deleteDocument(documentId: String) {
        cloud.call()
        cloud.delete(documentId)
    }

    companion object {
        const val ROOT = "account/1"
    }
}
