package com.ardia.android.film

import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.test.platform.app.InstrumentationRegistry
import com.ardia.android.sync.DocumentSyncFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Test

class Probe {
    private fun <T> op(name: String, block: () -> T): T? {
        val began = System.currentTimeMillis()
        return try {
            block().also { Log.i("Probe", "$name: ok in ${System.currentTimeMillis() - began} ms ${if (it is Collection<*>) "${it.size} entries" else ""}") }
        } catch (error: Throwable) {
            Log.i("Probe", "$name: FAILED after ${System.currentTimeMillis() - began} ms $error cause ${error.cause}")
            null
        }
    }

    @Test
    fun run() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val intent = app.packageManager.getLaunchIntentForPackage(app.packageName)!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = instrumentation.startActivitySync(intent) as ComponentActivity
        val picked = CountDownLatch(1)
        var tree: Uri? = null
        instrumentation.runOnMainSync {
            activity.activityResultRegistry.register("probe", ActivityResultContracts.OpenDocumentTree()) { tree = it; picked.countDown() }.launch(null)
        }
        Log.i("Probe", "picker open")
        check(picked.await(240, TimeUnit.SECONDS)) { "no folder picked" }
        val uri = checkNotNull(tree) { "picker cancelled" }
        val resolver = app.contentResolver
        Log.i("Probe", "picked $uri")
        op("take permission") { resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        Log.i("Probe", "persisted ${DocumentSyncFolder.hasPersistedAccess(resolver, uri.toString())}")
        val place = op("locate") { DocumentSyncFolder.locate(resolver, uri.toString()) } ?: return
        Log.i("Probe", "place $place")
        val folder = DocumentSyncFolder(resolver, place)
        op("list root") { folder.list("") }
        val chain = "m".repeat(26)
        op("list chain") { folder.list(chain) }
        val began = System.currentTimeMillis()
        for (n in 0 until 6) {
            val scope = "$chain/${('a' + n).toString().repeat(26)}"
            for (entry in op("list scope $n") { folder.list(scope) }.orEmpty()) op("read $n/${entry.name} ${entry.size} bytes") { folder.read("$scope/${entry.name}", 1_000_000uL).also { check(it.size.toULong() == entry.size) { "got ${it.size}" } } }
        }
        Log.i("Probe", "first pass over 6 scopes took ${System.currentTimeMillis() - began} ms")
        val mine = "$chain/${"z".repeat(26)}"
        op("create scope") { folder.createDirectory(mine) }
        for (n in 0 until 10) {
            val bytes = ByteArray(3000 + n) { (it * 7 + n).toByte() }
            op("write $n") { folder.write("$mine/file-$n.nns", bytes) }
            op("read back $n") { check(folder.read("$mine/file-$n.nns", 1_000_000uL).contentEquals(bytes)) { "different bytes" } }
        }
        for (after in listOf(20L, 60L, 75L, 90L, 105L, 120L, 200L, 300L, 600L, 1500L, 1900L, 1950L, 2000L, 2050L, 2150L, 2300L)) {
            val stopper = Thread { Thread.sleep(after); folder.cancelAll() }.apply { start() }
            op("stopped after $after ms") { folder.write("$mine/stopped-$after.nns", ByteArray(4000 + after.toInt()) { 2 }) }
            stopper.join(); folder.resume()
            op("next after $after ms") { folder.write("$mine/next-$after.nns", ByteArray(7000 + after.toInt()) { 3 }) }
        }
        op("overwrite 0") { folder.write("$mine/file-0.nns", ByteArray(5000) { 1 }) }
        op("list mine") { folder.list(mine) }?.forEach { Log.i("Probe", "mine has $it") }
        Thread.sleep(75_000)
        op("list root, stale") { folder.list("") }
        op("list mine, stale") { folder.list(mine) }?.forEach { Log.i("Probe", "mine later has $it") }
        op("read 1 later") { folder.read("$mine/file-1.nns", 1_000_000uL).also { check(it.size == 3001) { "got ${it.size} bytes" } } }
        op("remove 2") { folder.remove("$mine/file-2.nns") }
        Log.i("Probe", "done")
    }
}
