package dev.aah

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aah.lab.ShizukuFilesClient
import dev.aah.lab.ShizukuFilesStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class ShizukuExternalDataTest {
    @Test fun listReadAndCreateThroughShellUserService() {
        val run = InstrumentationRegistry.getArguments().getString("shizukuFixture")
        assumeTrue("Start the separate fixture APK and grant AAH access in Shizuku", run != null)
        requireNotNull(run)
        require(Regex("aah-qa-[a-z0-9]{8,40}").matches(run))
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = "dev.aah.test"
        fun note(message: String) = android.util.Log.i("AAHShizukuQA", message)
        runBlocking {
            val client = withContext(Dispatchers.Main) { ShizukuFilesClient(app) }
            try {
                withTimeout(10_000) { client.status.first { it == ShizukuFilesStatus.READY } }
                val ownerText = "owner $run\n"
                val newText = "AAH verified $run\n"
                val nativeResult = runCatching {
                    File(android.os.Environment.getExternalStorageDirectory(),
                        "Android/data/$fixture/files/$run/from-owner.txt").readText()
                }
                note("ordinary AAH UID=${android.os.Process.myUid()} cross-package read=" +
                    if (nativeResult.isFailure) "denied (${nativeResult.exceptionOrNull()?.message})" else "allowed")
                for (base in listOf("files", "cache")) {
                    val directory = "$base/$run"
                    val names = client.list(fixture, directory)
                    assertTrue("$directory: $names", "from-owner.txt" in names)
                    assertEquals(ownerText, client.read(fixture, "$directory/from-owner.txt"))
                    assertEquals(newText, client.create(fixture, "$directory/from-aah.txt", newText))
                    assertEquals(newText, client.read(fixture, "$directory/from-aah.txt"))
                    val collision = runCatching { client.create(fixture, "$directory/from-owner.txt", "collision") }
                    assertTrue("existing file must be preserved", collision.isFailure)
                    assertEquals(ownerText, client.read(fixture, "$directory/from-owner.txt"))
                    val edited = "edited by AAH $run\n"
                    val ownerPath = "$directory/from-owner.txt"
                    assertEquals(edited, client.replace(fixture, ownerPath, ownerText, edited))
                    assertEquals(edited, client.read(fixture, ownerPath))
                    assertTrue("stale update must fail", runCatching {
                        client.replace(fixture, ownerPath, ownerText, "stale")
                    }.isFailure)
                    assertEquals(edited, client.read(fixture, ownerPath))
                    note("$fixture/$directory: list, read, exclusive create, compare-and-replace, reread passed; collision and stale update refused")
                }
                val binary = runCatching { client.read(fixture, "files/$run/binary.bin") }
                assertTrue("binary must fail", binary.exceptionOrNull() is IOException)
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(byteArrayOf(0, -1, -2)).joinToString("") { "%02x".format(it) }
                assertEquals(digest, client.sha256(fixture, "files/$run/binary.bin"))
                val dbHash = client.read(fixture, "files/$run/owner-sha256.txt")
                assertEquals(dbHash, client.sha256(fixture, "files/$run/export.sqlite"))
                note("binary.bin raw bytes verified ($digest); external SQLite export matched owner SHA-256 ($dbHash)")
                val databaseFailure = runCatching { client.sha256(fixture, "files/$run/owner-only.sqlite") }.exceptionOrNull()
                assertTrue("owner-only DB errno: $databaseFailure", databaseFailure is IOException && databaseFailure.message.orEmpty().contains("拒绝"))
                val ro = "files/$run/readonly.txt"
                assertEquals("read only", client.read(fixture, ro))
                val writeFailure = runCatching { client.replace(fixture, ro, "read only", "changed") }.exceptionOrNull()
                assertTrue("read-only file must refuse a write: $writeFailure", writeFailure is IOException)
                assertEquals("read only", client.read(fixture, ro))
                note("owner-only external database read denied; read-only external text readable, edit denied and contents verified")
                val escape = runCatching { client.read(fixture, "files/$run/../from-owner.txt") }
                assertTrue("parent traversal must fail", escape.isFailure)
                note("binary preview refused; out-of-scope path refused")
            } finally {
                withContext(Dispatchers.Main) { client.close() }
            }
        }
    }
}
