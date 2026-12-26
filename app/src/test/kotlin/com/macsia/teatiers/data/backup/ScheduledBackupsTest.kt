package com.macsia.teatiers.data.backup

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException

class ScheduledBackupsTest {
    @TempDir lateinit var dir: File

    private class InMemoryPreferences : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            transform(data.value).also { data.value = it }
    }

    private val code = "A".repeat(32)
    private val key = "a".repeat(43)
    private val remote = mockk<BackupRemote>(relaxed = true)
    private val prefs = InMemoryPreferences()
    private val scheduler = mockk<BackupJobs>(relaxed = true)

    private fun coordinator(count: Int): ScheduledBackups {
        val manager = mockk<BackupManager>()
        coEvery { manager.importFrom(any()) } returns BackupResult.Imported(count)
        coEvery { manager.withSnapshot<Unit>(any()) } coAnswers {
            val file = dir.resolve("test.zip").apply { outputStream().use { BackupArchive.write(it, "{}", emptyList()) } }
            firstArg<suspend (File, Int) -> Unit>()(file, count)
        }
        val keys = mockk<DeviceCredential>()
        every { keys.seal(key) } returns "sealed"
        every { keys.open("sealed") } returns key
        every { remote.activate(code) } returns key
        val context = mockk<Context>()
        every { context.cacheDir } returns dir
        return ScheduledBackups(context, prefs, manager, keys, remote, scheduler)
    }

    @Test
    fun restorePausesAutomationUntilExplicitResume() = runTest {
        val backups = coordinator(1)
        backups.activate(code)
        backups.setAutomatic(true)
        val version = SnapshotInfo("older", 123L, 10, 1, 0, 0, 1)
        io.mockk.mockkStatic(android.net.Uri::class)
        try {
            every { android.net.Uri.fromFile(any()) } returns mockk()
            assertTrue(backups.restore(version) is BackupResult.Imported)
            val state = backups.settings.first()
            assertTrue(state.restored)
            assertFalse(state.automatic)
            assertEquals(123L, state.remoteTime)
            backups.setAutomatic(true)
            assertFalse(backups.settings.first().restored)
        } finally { io.mockk.unmockkStatic(android.net.Uri::class) }
    }

    @Test
    fun `activation stores only ciphertext and never uploads an empty collection`() = runTest {
        val backups = coordinator(0)
        backups.activate(code)
        assertFalse(backups.settings.first().automatic)
        assertFalse(prefs.data.value.asMap().containsValue(key))
        assertTrue(backups.save(background = true))
        assertTrue(runCatching { backups.save(false) }.exceptionOrNull() is EmptyCollection)
        verify(exactly = 0) { remote.upload(any(), any(), any(), any()) }
    }

    @Test
    fun `failed upload does not advance last success and retries on the same device`() = runTest {
        val backups = coordinator(1)
        backups.activate(code)
        every { remote.upload(any(), any(), any(), any()) } throws IOException()
        assertTrue(runCatching { backups.save(false) }.isFailure)
        assertTrue(backups.settings.first().remoteError)
        assertEquals(null, backups.settings.first().remoteTime)
        every { remote.upload(any(), any(), any(), any()) } returns SnapshotInfo("id", 1, 1, 1, 1, 1, 1)
        assertTrue(backups.save(false))
        val retried = backups.settings.first()
        assertTrue(retried.remoteTime != null && !retried.remoteError)
        backups.disconnect()
        verify(exactly = 1) { scheduler.cancel() }
        verify(exactly = 1) { remote.revoke(key) }
        assertFalse(backups.settings.first().connected)
    }

    @Test
    fun `a matching version skips upload and a second device cannot overwrite it silently`() = runTest {
        val backups = coordinator(1)
        backups.activate(code)
        val head = SnapshotInfo("id", 1, 1, 1, 1, 1, 1)
        every { remote.upload(any(), any(), any(), null) } returns head
        every { remote.history(key) } returns listOf(head)
        backups.save(false)
        backups.save(false)
        every { remote.history(key) } returns listOf(head.copy(id = "changed"))
        assertTrue(runCatching { backups.save(false) }.exceptionOrNull() is BackupConflict)
        assertTrue(backups.settings.first().conflict)
        verify(exactly = 1) { remote.upload(any(), any(), any(), any()) }
        every { remote.upload(any(), any(), any(), "changed") } returns head
        backups.save(false, "changed")
        assertFalse(backups.settings.first().conflict)
    }

    @Test
    fun `a redirect cannot forward an activation secret and a bad checksum fails download`() {
        val requests = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request.url.toString())
            val activate = request.url.encodedPath.endsWith("/activate")
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (activate) 307 else 200).message("fixture")
                .header("Location", "https://other.invalid/")
                .header("X-Backup-SHA256", "0".repeat(64))
                .body("fixture".toResponseBody()).build()
        }.build()
        val api = BackupRemote(client, "https://test.invalid/backups/")
        assertThrows(IOException::class.java) { api.activate(code) }
        assertThrows(IllegalStateException::class.java) { api.download(key, dir.resolve("bad.zip")) }
        assertEquals(listOf("https://test.invalid/backups/activate", "https://test.invalid/backups/latest"), requests)
    }
}
