package io.github.km20197.limpadroid.trash

import io.github.km20197.limpadroid.data.db.OperationHistoryDao
import io.github.km20197.limpadroid.data.db.OperationHistoryEntity
import io.github.km20197.limpadroid.data.db.ScanCandidateDao
import io.github.km20197.limpadroid.data.fs.StorageRootResolution
import io.github.km20197.limpadroid.data.fs.StorageVolumeResolver
import io.github.km20197.limpadroid.data.log.ScanLogger
import io.github.km20197.limpadroid.domain.fs.DefaultPathGuard
import io.github.km20197.limpadroid.domain.fs.Hasher
import io.github.km20197.limpadroid.domain.fs.PermanentDeleter
import io.github.km20197.limpadroid.domain.fs.MediaScannerHook
import io.github.km20197.limpadroid.domain.fs.PathGuardResult
import io.github.km20197.limpadroid.domain.fs.SystemTrashGateway
import io.github.km20197.limpadroid.domain.fs.SystemTrashPurgeResult
import io.github.km20197.limpadroid.domain.fs.SystemTrashStats
import io.github.km20197.limpadroid.domain.model.AppClock
import io.github.km20197.limpadroid.domain.model.BatchTrashMoveSummary
import io.github.km20197.limpadroid.domain.model.Candidate
import io.github.km20197.limpadroid.domain.model.Category
import io.github.km20197.limpadroid.domain.model.MediaStoreRepairSummary
import io.github.km20197.limpadroid.domain.model.LegacyTrashInfo
import io.github.km20197.limpadroid.domain.model.OperationHistoryRecord
import io.github.km20197.limpadroid.domain.model.OperationType
import io.github.km20197.limpadroid.domain.model.PurgeSummary
import io.github.km20197.limpadroid.domain.model.ScanCandidateRecord
import io.github.km20197.limpadroid.domain.model.TrashStats
import io.github.km20197.limpadroid.domain.scan.rules.DuplicateKeepPolicy
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class TrashRepository(
  private val operationHistoryDao: OperationHistoryDao,
  private val storageVolumeResolver: StorageVolumeResolver,
  private val mediaScannerHook: MediaScannerHook,
  private val scanLogger: ScanLogger,
  private val applicationId: String,
  private val permanentDeleter: PermanentDeleter = PermanentDeleter(),
  private val clock: AppClock = AppClock.System,
  private val scanCandidateDao: ScanCandidateDao? = null,
  private val systemTrashGateway: SystemTrashGateway = SystemTrashGateway.NoOp,
  private val usableSpaceProvider: (Path) -> Long = { path ->
    runCatching { path.toFile().usableSpace }.getOrDefault(0L)
  },
) {
  private val mutex = Mutex()
  private val _systemTrashStats = MutableStateFlow(SystemTrashStats())

  val trashStats: Flow<TrashStats> = _systemTrashStats.map { systemTrash ->
    TrashStats(
      systemTrashCount = systemTrash.itemCount,
      systemTrashBytes = systemTrash.totalBytes,
    )
  }

  val recentHistory: Flow<List<OperationHistoryRecord>> =
    operationHistoryDao.observeRecent().map { list -> list.map { it.toDomain() } }

  suspend fun refreshSystemTrashStats() {
    val stats = try {
      systemTrashGateway.queryStats()
    } catch (ce: CancellationException) {
      throw ce
    } catch (_: Throwable) {
      return
    }
    _systemTrashStats.value = stats
  }

  private sealed interface PermanentDeleteResult {
    data class Deleted(val bytes: Long) : PermanentDeleteResult
    data object Skipped : PermanentDeleteResult
    data class Failed(val reason: String) : PermanentDeleteResult
  }

  /**
   * Exclui definitivamente os candidatos, aplicando as mesmas verificações da movimentação:
   * caminho permitido, tamanho, data, hash (duplicatas) e a regra de manter ao menos uma cópia por grupo.
   */
  suspend fun deleteCandidatesPermanently(
    records: List<ScanCandidateRecord>,
    userExcludedPaths: Set<Path> = emptySet(),
  ): BatchTrashMoveSummary = mutex.withLock {
    if (records.isEmpty()) {
      return@withLock BatchTrashMoveSummary(
        movedCandidateIds = emptyList(),
        movedBytes = 0L,
        staleOrSkippedCount = 0,
        failedCount = 0,
      )
    }

    val presentRecords = ArrayList<ScanCandidateRecord>(records.size)
    var missingDuplicateCount = 0
    for (record in records) {
      if (record.candidate.category == Category.DUPLICATE &&
        !Files.exists(Paths.get(record.candidate.path), LinkOption.NOFOLLOW_LINKS)
      ) {
        missingDuplicateCount += 1
      } else {
        presentRecords.add(record)
      }
    }

    val existingGroupCounts = HashMap<Pair<String, String>, Int>()
    if (scanCandidateDao != null) {
      val dupGroups = presentRecords
        .filter { it.candidate.category == Category.DUPLICATE && !it.candidate.groupId.isNullOrBlank() }
        .map { it.sessionId to it.candidate.groupId!! }
        .distinct()
      for ((sessionId, groupId) in dupGroups) {
        val groupItems = scanCandidateDao.getForGroup(sessionId, groupId)
        existingGroupCounts[sessionId to groupId] = groupItems.count { item ->
          Files.exists(Paths.get(item.path), LinkOption.NOFOLLOW_LINKS)
        }
      }
    }

    val (safeRecords, invariantBlocked) = DuplicateKeepPolicy.partitionBatchPreservingAtLeastOne(
      batchRecords = presentRecords,
      existingCopiesInGroupProvider = { sessionId, groupId ->
        existingGroupCounts[sessionId to groupId] ?: 0
      },
    )

    for (blocked in invariantBlocked) {
      scanLogger.logEvent(
        "DELETE_BLOCKED_INVARIANT",
        "path=${blocked.candidate.path} group=${blocked.candidate.groupId}",
      )
    }

    val deletedIds = mutableListOf<Long>()
    val deletedPaths = mutableListOf<String>()
    var deletedBytes = 0L
    var skipped = missingDuplicateCount + invariantBlocked.size
    var failed = 0

    for (record in safeRecords.sortedByDescending { it.candidate.path.length }) {
      when (val result = deletePermanentlyUnlocked(record.candidate, userExcludedPaths)) {
        is PermanentDeleteResult.Deleted -> {
          deletedIds.add(record.id)
          deletedPaths.add(record.candidate.path)
          deletedBytes += result.bytes
        }
        is PermanentDeleteResult.Skipped -> skipped += 1
        is PermanentDeleteResult.Failed -> failed += 1
      }
    }

    if (deletedPaths.isNotEmpty()) {
      runCatching { mediaScannerHook.scanPaths(deletedPaths) }
      operationHistoryDao.insert(
        OperationHistoryEntity(
          operationType = OperationType.DELETE_PERMANENT.name,
          category = null,
          itemCount = deletedIds.size,
          totalBytes = deletedBytes,
          timestamp = clock.nowMillis(),
          detail = null,
        ),
      )
      scanLogger.logEvent("DELETE_PERMANENT_DONE", "count=${deletedIds.size} bytes=$deletedBytes")
    }

    BatchTrashMoveSummary(
      movedCandidateIds = deletedIds,
      movedBytes = deletedBytes,
      staleOrSkippedCount = skipped,
      failedCount = failed,
    )
  }

  private suspend fun deletePermanentlyUnlocked(
    candidate: Candidate,
    userExcludedPaths: Set<Path>,
  ): PermanentDeleteResult {
    val storageRoot = when (val resolution = storageVolumeResolver.resolvePrimarySharedStorage()) {
      is StorageRootResolution.Available -> resolution.rootPath
      is StorageRootResolution.Unavailable -> return PermanentDeleteResult.Failed(resolution.reason)
    }

    val pathGuard = DefaultPathGuard(
      rawStorageRoot = storageRoot,
      applicationId = applicationId,
      userExcludedPaths = userExcludedPaths,
    )
    val sourcePath = Paths.get(candidate.path)
    if (pathGuard.validate(sourcePath) is PathGuardResult.Rejected) {
      scanLogger.logEvent("DELETE_REJECTED", "path=${candidate.path}")
      return PermanentDeleteResult.Skipped
    }

    if (!Files.exists(sourcePath, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(sourcePath)) {
      return PermanentDeleteResult.Skipped
    }

    if (Files.isDirectory(sourcePath, LinkOption.NOFOLLOW_LINKS) &&
      pathGuard.hasProtectedDescendant(sourcePath)
    ) {
      scanLogger.logEvent("DELETE_REJECTED", "path=${candidate.path} reason=CONTAINS_PROTECTED_DESCENDANT")
      return PermanentDeleteResult.Skipped
    }

    if (Files.isRegularFile(sourcePath, LinkOption.NOFOLLOW_LINKS)) {
      val expectedSize = candidate.sizeBytes
      val expectedMtime = candidate.lastModified
      val currentSize = Files.size(sourcePath)
      val currentMtime = Files.getLastModifiedTime(sourcePath, LinkOption.NOFOLLOW_LINKS).toMillis()
      if (expectedSize != null && currentSize != expectedSize) return PermanentDeleteResult.Skipped
      if (expectedMtime != null && currentMtime != expectedMtime) return PermanentDeleteResult.Skipped
      if (candidate.category == Category.DUPLICATE) {
        val expectedSha256 = candidate.groupId?.takeIf { isValidSha256Hex(it) }
        if (expectedSha256 != null) {
          val currentSha256 = runCatching { Hasher.sha256(sourcePath) }.getOrNull()
          if (currentSha256 == null || !currentSha256.equals(expectedSha256, ignoreCase = true)) {
            return PermanentDeleteResult.Skipped
          }
        }
      }
    }

    val freedBytes = candidate.sizeBytes ?: 0L
    return try {
      permanentDeleter.deletePathPermanently(sourcePath)
      PermanentDeleteResult.Deleted(freedBytes)
    } catch (ce: CancellationException) {
      throw ce
    } catch (t: Throwable) {
      scanLogger.logEvent("DELETE_FAILED", "path=${candidate.path} reason=${t.message}")
      PermanentDeleteResult.Failed(t.message ?: t.javaClass.simpleName)
    }
  }

  /** Localiza a pasta da lixeira antiga. Retorna null se não existir ou se for link simbólico. */
  private fun resolveLegacyTrashDirOrNull(): Path? {
    val root = (storageVolumeResolver.resolvePrimarySharedStorage() as? StorageRootResolution.Available)
      ?.rootPath ?: return null
    val dir = root.resolve("Documents").resolve("LimpaDroid").resolve(LEGACY_TRASH_DIR_NAME)
    if (Files.isSymbolicLink(dir) || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return null
    return dir
  }

  suspend fun inspectLegacyTrash(): LegacyTrashInfo? = withContext(Dispatchers.IO) {
    val dir = resolveLegacyTrashDirOrNull() ?: return@withContext null
    var count = 0
    var bytes = 0L
    Files.walkFileTree(
      dir,
      object : java.nio.file.SimpleFileVisitor<Path>() {
        override fun visitFile(
          file: Path,
          attrs: java.nio.file.attribute.BasicFileAttributes,
        ): java.nio.file.FileVisitResult {
          if (attrs.isRegularFile && !attrs.isSymbolicLink) {
            count += 1
            bytes += attrs.size()
          }
          return java.nio.file.FileVisitResult.CONTINUE
        }

        override fun visitFileFailed(file: Path, exc: java.io.IOException): java.nio.file.FileVisitResult =
          java.nio.file.FileVisitResult.CONTINUE
      },
    )
    LegacyTrashInfo(fileCount = count, totalBytes = bytes)
  }

  /** Exclui definitivamente a pasta da lixeira antiga. Deve ser chamada somente após confirmação do usuário. */
  suspend fun deleteLegacyTrash(): PurgeSummary = mutex.withLock {
    val dir = resolveLegacyTrashDirOrNull() ?: return@withLock PurgeSummary(0, 0L)
    val info = inspectLegacyTrash() ?: return@withLock PurgeSummary(0, 0L)
    val removed = permanentDeleter.deletePathPermanently(dir)
    operationHistoryDao.insert(
      OperationHistoryEntity(
        operationType = OperationType.DELETE_PERMANENT.name,
        category = null,
        itemCount = info.fileCount,
        totalBytes = info.totalBytes,
        timestamp = clock.nowMillis(),
        detail = "Lixeira de versões anteriores (migração)",
      ),
    )
    scanLogger.logEvent("LEGACY_TRASH_DELETED", "files=${removed.size} bytes=${info.totalBytes}")
    PurgeSummary(purgedCount = info.fileCount, freedBytes = info.totalBytes)
  }

  suspend fun repairStaleMediaStore(
    records: List<ScanCandidateRecord>,
    userExcludedPaths: Set<Path> = emptySet(),
  ): MediaStoreRepairSummary = mutex.withLock {
    if (records.isEmpty()) {
      return@withLock MediaStoreRepairSummary(repairedCandidateIds = emptyList(), rejectedOrExistingCount = 0)
    }
    val rootResolution = storageVolumeResolver.resolvePrimarySharedStorage()
    val storageRoot = when (rootResolution) {
      is StorageRootResolution.Available -> rootResolution.rootPath
      is StorageRootResolution.Unavailable -> {
        return@withLock MediaStoreRepairSummary(
          repairedCandidateIds = emptyList(),
          rejectedOrExistingCount = records.size,
        )
      }
    }

    val pathGuard = DefaultPathGuard(
      rawStorageRoot = storageRoot,
      applicationId = applicationId,
      userExcludedPaths = userExcludedPaths,
    )
    val validRecords = mutableListOf<ScanCandidateRecord>()
    var skipped = 0

    for (record in records) {
      val path = Paths.get(record.candidate.path)
      val allowed = pathGuard.validate(path) is PathGuardResult.Allowed
      val stillMissing = !Files.exists(path, LinkOption.NOFOLLOW_LINKS)
      if (allowed && stillMissing) {
        validRecords.add(record)
      } else {
        skipped += 1
      }
    }

    if (validRecords.isNotEmpty()) {
      mediaScannerHook.scanPaths(validRecords.map { it.candidate.path })
      val now = clock.nowMillis()
      operationHistoryDao.insert(
        OperationHistoryEntity(
          operationType = OperationType.MEDIASTORE_REPAIR.name,
          category = Category.SUPERFLUOUS.name,
          itemCount = validRecords.size,
          totalBytes = 0L,
          timestamp = now,
          detail = "Registros MediaStore atualizados (${validRecords.size})",
        ),
      )
      scanLogger.logEvent("MEDIASTORE_REPAIRED", "count=${validRecords.size}")
    }

    MediaStoreRepairSummary(
      repairedCandidateIds = validRecords.map { it.id },
      rejectedOrExistingCount = skipped,
    )
  }

  private fun OperationHistoryEntity.toDomain(): OperationHistoryRecord = OperationHistoryRecord(
    id = id,
    operationType = runCatching { OperationType.valueOf(operationType) }.getOrDefault(OperationType.MOVE_TO_TRASH),
    category = category?.let { raw -> runCatching { Category.valueOf(raw) }.getOrNull() },
    itemCount = itemCount,
    totalBytes = totalBytes,
    timestamp = timestamp,
    detail = detail,
  )

  private fun isValidSha256Hex(raw: String): Boolean =
    raw.length == 64 && raw.all { ch -> ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F' }

  companion object {
    const val CLEANUP_SAFETY_MARGIN_BYTES = 100L * 1024L * 1024L
  }

  /** Esvazia a lixeira do sistema (MediaStore). Usada pela purga diária. */
  suspend fun emptySystemTrashDaily(): PurgeSummary = mutex.withLock {
    val now = clock.nowMillis()
    val result = try {
      systemTrashGateway.emptySystemTrash()
    } catch (ce: CancellationException) {
      throw ce
    } catch (t: Throwable) {
      scanLogger.logEvent("SYSTEM_TRASH_EMPTY_FAILED", "reason=${t.message}")
      SystemTrashPurgeResult()
    }
    _systemTrashStats.value = try {
      systemTrashGateway.queryStats()
    } catch (ce: CancellationException) {
      throw ce
    } catch (_: Throwable) {
      SystemTrashStats()
    }
    if (result.purgedCount > 0) {
      operationHistoryDao.insert(
        OperationHistoryEntity(
          operationType = OperationType.EMPTY_TRASH.name,
          category = null,
          itemCount = result.purgedCount,
          totalBytes = result.freedBytes,
          timestamp = now,
          detail = "Lixeira do sistema (purga diária)",
        ),
      )
      scanLogger.logEvent("SYSTEM_TRASH_EMPTIED_DAILY", "count=${result.purgedCount} bytes=${result.freedBytes}")
    }
    PurgeSummary(purgedCount = result.purgedCount, freedBytes = result.freedBytes)
  }
}

private const val LEGACY_TRASH_DIR_NAME = ".lixeira"
