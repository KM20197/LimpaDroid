package io.github.km20197.limpadroid.domain.model

enum class OperationType {
  MOVE_TO_TRASH,
  RESTORE,
  PURGE_EXPIRED,
  PURGE_MANUAL,
  EMPTY_TRASH,
  MEDIASTORE_REPAIR,
  DELETE_PERMANENT,
}

data class TrashStats(
  val inTrashCount: Int = 0,
  val inTrashBytes: Long = 0L,
  val expiringSoonCount: Int = 0,
  val purgedCount: Int = 0,
  val freedBytes: Long = 0L,
  val systemTrashCount: Int = 0,
  val systemTrashBytes: Long = 0L,
)

data class OperationHistoryRecord(
  val id: Long = 0L,
  val operationType: OperationType,
  val category: Category?,
  val itemCount: Int,
  val totalBytes: Long,
  val timestamp: Long,
  val detail: String? = null,
)

fun interface AppClock {
  fun nowMillis(): Long

  companion object {
    val System: AppClock = AppClock { java.lang.System.currentTimeMillis() }
  }
}

data class PurgeSummary(
  val purgedCount: Int,
  val freedBytes: Long,
)

data class BatchTrashMoveSummary(
  val movedCandidateIds: List<Long>,
  val movedBytes: Long,
  val staleOrSkippedCount: Int,
  val failedCount: Int,
)

data class MediaStoreRepairSummary(
  val repairedCandidateIds: List<Long>,
  val rejectedOrExistingCount: Int,
)

/** Pasta da lixeira interna de versões anteriores (Documents/LimpaDroid/.lixeira), ainda presente. */
data class LegacyTrashInfo(
  val fileCount: Int,
  val totalBytes: Long,
)
