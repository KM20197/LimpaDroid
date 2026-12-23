package io.github.km20197.limpadroid.data.scan

import io.github.km20197.limpadroid.domain.model.Candidate
import io.github.km20197.limpadroid.domain.model.Category
import io.github.km20197.limpadroid.domain.model.Confidence
import io.github.km20197.limpadroid.domain.model.ScanCandidateRecord
import io.github.km20197.limpadroid.domain.scan.rules.SuperfluousRuleId
import org.junit.Assert.assertEquals
import org.junit.Test

class ScanRepositoryDeduplicationTest {

  @Test
  fun `deduplicatePreselectedRecords collapses exact duplicates and descendants while keeping stale mediastore separate`() {
    val parentDir = candidateRecord(
      id = 1L,
      path = "/storage/emulated/0/Download/orphan_dir/",
      sizeBytes = 0L,
      category = Category.ORPHAN,
      ruleId = "ORPHAN_ROOT_KNOWN",
    )
    val childFile = candidateRecord(
      id = 2L,
      path = "/storage/emulated/0/Download/orphan_dir/sub/../file.tmp",
      sizeBytes = 4_096L,
      category = Category.SUPERFLUOUS,
      ruleId = SuperfluousRuleId.PARTIAL_DL.ruleId,
    )
    val exactDup = candidateRecord(
      id = 3L,
      path = "/storage/emulated/0/Download/shared.bin",
      sizeBytes = 2_048L,
      category = Category.SUPERFLUOUS,
      ruleId = SuperfluousRuleId.OLD_APK.ruleId,
    )
    val exactDupAgain = candidateRecord(
      id = 4L,
      path = "/storage/emulated/0/Download/./shared.bin",
      sizeBytes = 2_048L,
      category = Category.DUPLICATE,
      ruleId = "DUPLICATE_PRIORITY",
    )
    val siblingDirFile = candidateRecord(
      id = 5L,
      path = "/storage/emulated/0/Download/orphan_dir2/keep.tmp",
      sizeBytes = 1_024L,
      category = Category.SUPERFLUOUS,
      ruleId = SuperfluousRuleId.PARTIAL_DL.ruleId,
    )
    val staleMediaInsideParent = candidateRecord(
      id = 6L,
      path = "/storage/emulated/0/Download/orphan_dir/ghost.jpg",
      sizeBytes = 0L,
      category = Category.SUPERFLUOUS,
      ruleId = SuperfluousRuleId.STALE_MEDIASTORE.ruleId,
    )
    val staleMediaDup = candidateRecord(
      id = 7L,
      path = "/storage/emulated/0/Download/orphan_dir/./ghost.jpg",
      sizeBytes = 0L,
      category = Category.SUPERFLUOUS,
      ruleId = SuperfluousRuleId.STALE_MEDIASTORE.ruleId,
    )

    val result = ScanRepository.deduplicatePreselectedRecords(
      listOf(
        childFile,
        parentDir,
        exactDup,
        exactDupAgain,
        siblingDirFile,
        staleMediaInsideParent,
        staleMediaDup,
      ),
    )

    assertEquals(listOf(1L, 3L, 5L, 6L), result.map { it.id })
  }

  private fun candidateRecord(
    id: Long,
    path: String,
    sizeBytes: Long,
    category: Category,
    ruleId: String,
  ): ScanCandidateRecord = ScanCandidateRecord(
    id = id,
    sessionId = "s-$id",
    candidate = Candidate(
      path = path,
      sizeBytes = sizeBytes,
      lastModified = 1_000L,
      category = category,
      ruleId = ruleId,
      confidence = Confidence.HIGH,
      preselected = true,
    ),
  )
}
