package io.github.km20197.limpadroid.trash

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.github.km20197.limpadroid.data.db.LimpaDroidDatabase
import io.github.km20197.limpadroid.data.fs.StorageRootResolution
import io.github.km20197.limpadroid.data.fs.StorageVolumeResolver
import io.github.km20197.limpadroid.data.log.ScanLogger
import io.github.km20197.limpadroid.domain.fs.MediaScannerHook
import io.github.km20197.limpadroid.domain.fs.SystemTrashGateway
import io.github.km20197.limpadroid.domain.fs.SystemTrashPurgeResult
import io.github.km20197.limpadroid.domain.fs.SystemTrashStats
import io.github.km20197.limpadroid.domain.model.AppClock
import io.github.km20197.limpadroid.domain.model.OperationType
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TrashRepositoryIntegrationTest {

  @get:Rule
  val tmp = TemporaryFolder()

  private lateinit var db: LimpaDroidDatabase
  private lateinit var storageRoot: Path
  private lateinit var systemGateway: FakeSystemTrashGateway
  private lateinit var repo: TrashRepository

  @Before
  fun setUp() {
    db = Room.inMemoryDatabaseBuilder(
      ApplicationProvider.getApplicationContext(),
      LimpaDroidDatabase::class.java,
    ).allowMainThreadQueries().build()
    storageRoot = tmp.newFolder("storage").toPath()
    systemGateway = FakeSystemTrashGateway()
    repo = TrashRepository(
      operationHistoryDao = db.operationHistoryDao(),
      storageVolumeResolver = object : StorageVolumeResolver {
        override fun resolvePrimarySharedStorage(): StorageRootResolution =
          StorageRootResolution.Available(storageRoot, "Armazenamento de teste")
      },
      mediaScannerHook = MediaScannerHook { },
      scanLogger = object : ScanLogger {
        override fun logEvent(tag: String, message: String) = Unit
      },
      applicationId = "io.github.km20197.limpadroid",
      clock = AppClock { 1_700_000_000_000L },
      systemTrashGateway = systemGateway,
    )
  }

  @After
  fun tearDown() {
    db.close()
  }

  @Test
  fun `emptySystemTrashDaily returns purged totals and records history`() = runBlocking {
    systemGateway.purgeResult = SystemTrashPurgeResult(purgedCount = 3, freedBytes = 300L)

    val summary = repo.emptySystemTrashDaily()

    assertEquals(3, summary.purgedCount)
    assertEquals(300L, summary.freedBytes)
    val history = db.operationHistoryDao().observeRecent().first()
    assertTrue(
      history.any {
        it.operationType == OperationType.EMPTY_TRASH.name &&
          it.itemCount == 3 &&
          it.totalBytes == 300L
      },
    )
  }

  @Test
  fun `emptySystemTrashDaily records nothing when system trash is already empty`() = runBlocking {
    systemGateway.purgeResult = SystemTrashPurgeResult()

    val summary = repo.emptySystemTrashDaily()

    assertEquals(0, summary.purgedCount)
    val history = db.operationHistoryDao().observeRecent().first()
    assertFalse(history.any { it.operationType == OperationType.EMPTY_TRASH.name })
  }

  @Test
  fun `inspectLegacyTrash returns null when legacy folder is absent`() = runBlocking {
    assertNull(repo.inspectLegacyTrash())
  }

  @Test
  fun `inspectLegacyTrash counts regular files and their total size`() = runBlocking {
    val legacy = legacyDir()
    Files.writeString(legacy.resolve(".nomedia"), "")
    val item = Files.createDirectories(legacy.resolve("20261117").resolve("id-1"))
    Files.writeString(item.resolve("payload"), "1234")

    val info = repo.inspectLegacyTrash()

    assertEquals(2, info?.fileCount)
    assertEquals(4L, info?.totalBytes)
  }

  @Test
  fun `deleteLegacyTrash removes folder and records history`() = runBlocking {
    val legacy = legacyDir()
    val item = Files.createDirectories(legacy.resolve("id-1"))
    Files.writeString(item.resolve("payload"), "abcdef")

    val summary = repo.deleteLegacyTrash()

    assertEquals(1, summary.purgedCount)
    assertEquals(6L, summary.freedBytes)
    assertFalse(Files.exists(legacy, LinkOption.NOFOLLOW_LINKS))
    val history = db.operationHistoryDao().observeRecent().first()
    assertTrue(
      history.any {
        it.operationType == OperationType.DELETE_PERMANENT.name &&
          it.detail == "Lixeira de versões anteriores (migração)"
      },
    )
  }

  @Test
  fun `deleteLegacyTrash does nothing when legacy folder is absent`() = runBlocking {
    val summary = repo.deleteLegacyTrash()

    assertEquals(0, summary.purgedCount)
    assertEquals(0L, summary.freedBytes)
  }

  private fun legacyDir(): Path =
    Files.createDirectories(storageRoot.resolve("Documents").resolve("LimpaDroid").resolve(".lixeira"))

  private class FakeSystemTrashGateway : SystemTrashGateway {
    var stats: SystemTrashStats = SystemTrashStats()
    var purgeResult: SystemTrashPurgeResult = SystemTrashPurgeResult()

    override suspend fun queryStats(): SystemTrashStats = stats

    override suspend fun emptySystemTrash(): SystemTrashPurgeResult = purgeResult
  }
}
