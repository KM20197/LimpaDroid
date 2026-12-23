package io.github.km20197.limpadroid.ui.home

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.km20197.limpadroid.BuildConfig
import io.github.km20197.limpadroid.data.permission.PermissionChecker
import io.github.km20197.limpadroid.data.prefs.AppPreferencesRepository
import io.github.km20197.limpadroid.domain.model.Category
import io.github.km20197.limpadroid.domain.model.CategorySummary
import io.github.km20197.limpadroid.domain.model.LegacyTrashInfo
import io.github.km20197.limpadroid.domain.model.OverallCleanupOverview
import io.github.km20197.limpadroid.domain.model.ScanCandidateRecord
import io.github.km20197.limpadroid.domain.model.ScanScope
import io.github.km20197.limpadroid.domain.model.ScanSession
import io.github.km20197.limpadroid.domain.model.TrashStats
import io.github.km20197.limpadroid.domain.pkg.InstalledAppsRepository
import io.github.km20197.limpadroid.domain.scan.rules.SuperfluousRuleId
import io.github.km20197.limpadroid.scan.ScanController
import io.github.km20197.limpadroid.scan.ScanStartResult
import io.github.km20197.limpadroid.trash.TrashController
import io.github.km20197.limpadroid.ui.results.CategoryResultsFeedback
import java.nio.file.Paths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class HomeUiState(
  val hasAllFilesAccess: Boolean = false,
  val hasNotificationPermission: Boolean = false,
  val versionName: String = BuildConfig.VERSION_NAME,
  val versionCode: Int = BuildConfig.VERSION_CODE,
  val latestScanSession: ScanSession? = null,
  val scanActionMessage: String? = null,
  val trashStats: TrashStats = TrashStats(),
  val superfluousSummary: CategorySummary = CategorySummary(Category.SUPERFLUOUS),
  val orphanSummary: CategorySummary = CategorySummary(Category.ORPHAN),
  val duplicateSummary: CategorySummary = CategorySummary(Category.DUPLICATE),
  val whatsappSummary: CategorySummary = CategorySummary(Category.WHATSAPP),
  val cleanupOverview: OverallCleanupOverview = OverallCleanupOverview(),
  val pendingTotalCleanupOverview: OverallCleanupOverview? = null,
  val isCleanupRunning: Boolean = false,
  val isTotalCleanupConfirmationVisible: Boolean = false,
  val totalCleanupFeedback: CategoryResultsFeedback? = null,
  val legacyTrashInfo: LegacyTrashInfo? = null,
)

class HomeViewModel(
  private val permissionChecker: PermissionChecker,
  private val scanController: ScanController,
  private val trashController: TrashController,
  private val installedAppsRepository: InstalledAppsRepository? = null,
  private val preferencesRepository: AppPreferencesRepository? = null,
) : ViewModel() {

  private val _uiState = MutableStateFlow(
    HomeUiState(
      hasAllFilesAccess = permissionChecker.hasAllFilesAccess(),
      hasNotificationPermission = permissionChecker.hasNotificationPermission(),
    ),
  )
  val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

  private val isSubmittingTotalCleanup = MutableStateFlow(false)
  private var isLoadingTotalCleanupSnapshot = false
  private var pendingTotalCleanupBySession: Map<String, List<ScanCandidateRecord>>? = null

  init {
    viewModelScope.launch {
      try {
        maybeOfferLegacyTrashCleanup()
      } catch (ce: CancellationException) {
        throw ce
      } catch (_: Throwable) {
        // Falha na verificação não impede a abertura da tela.
      }
    }
    viewModelScope.launch {
      try {
        scanController.reconcileInterruptedSessions()
      } catch (ce: CancellationException) {
        throw ce
      } catch (_: Throwable) {
        // Falha transitória não interrompe a abertura da tela.
      }
    }
    viewModelScope.launch {
      combine(isSubmittingTotalCleanup, trashController.isBatchCleanupRunning) { local, remote ->
        local || remote
      }.collect { running ->
        _uiState.update { it.copy(isCleanupRunning = running) }
      }
    }
    viewModelScope.launch {
      scanController.latestSession.collect { session ->
        _uiState.update { current ->
          current.copy(latestScanSession = session)
        }
      }
    }
    viewModelScope.launch {
      trashController.trashStats.collect { stats ->
        _uiState.update { current ->
          current.copy(trashStats = stats)
        }
      }
    }
    viewModelScope.launch {
      installedAppsRepository?.let { repo ->
        try {
          repo.syncKnownApps()
        } catch (ce: CancellationException) {
          throw ce
        } catch (_: Throwable) {
          // Sincronização auxiliar: falha não bloqueia a tela.
        }
      }
    }
    viewModelScope.launch {
      scanController.observeOverallCleanupOverview().collect { overview ->
        _uiState.update { current ->
          current.copy(cleanupOverview = overview)
        }
      }
    }
    viewModelScope.launch {
      scanController.observeCategorySummary(Category.SUPERFLUOUS).collect { summary ->
        _uiState.update { current ->
          current.copy(superfluousSummary = summary)
        }
      }
    }
    viewModelScope.launch {
      scanController.observeCategorySummary(Category.ORPHAN).collect { summary ->
        _uiState.update { current ->
          current.copy(orphanSummary = summary)
        }
      }
    }
    viewModelScope.launch {
      scanController.observeCategorySummary(Category.DUPLICATE).collect { summary ->
        _uiState.update { current ->
          current.copy(duplicateSummary = summary)
        }
      }
    }
    viewModelScope.launch {
      scanController.observeCategorySummary(Category.WHATSAPP).collect { summary ->
        _uiState.update { current ->
          current.copy(whatsappSummary = summary)
        }
      }
    }
  }

  fun refreshPermissions() {
    val hasAllFiles = permissionChecker.hasAllFilesAccess()
    _uiState.update { current ->
      current.copy(
        hasAllFilesAccess = hasAllFiles,
        hasNotificationPermission = permissionChecker.hasNotificationPermission(),
      )
    }
    if (hasAllFiles) {
      viewModelScope.launch {
        try {
          trashController.refreshSystemTrashStats()
        } catch (ce: CancellationException) {
          throw ce
        } catch (_: Throwable) {
          // Estatística auxiliar da lixeira do sistema.
        }
      }
    }
  }

  fun startFullScan() {
    startScanWithScope(ScanScope.FULL)
  }

  fun startInfrastructureScan() {
    startScanWithScope(ScanScope.INFRASTRUCTURE)
  }

  fun startCategoryScan(category: Category) {
    val scope = when (category) {
      Category.SUPERFLUOUS -> ScanScope.SUPERFLUOUS
      Category.ORPHAN -> ScanScope.ORPHAN
      Category.DUPLICATE -> ScanScope.DUPLICATE
      Category.WHATSAPP -> ScanScope.WHATSAPP
    }
    startScanWithScope(scope)
  }

  private fun startScanWithScope(scope: ScanScope) {
    viewModelScope.launch {
      if (!permissionChecker.hasAllFilesAccess()) return@launch
      when (val result = scanController.startNewScan(scope)) {
        is ScanStartResult.Started, is ScanStartResult.AlreadyRunning -> {
          _uiState.update { it.copy(scanActionMessage = null) }
        }
        is ScanStartResult.StorageUnavailable -> {
          _uiState.update { it.copy(scanActionMessage = result.reason) }
        }
      }
    }
  }

  fun requestTotalCleanup() {
    val state = _uiState.value
    if (
      !state.hasAllFilesAccess ||
      state.isCleanupRunning ||
      isLoadingTotalCleanupSnapshot ||
      state.isTotalCleanupConfirmationVisible ||
      !state.cleanupOverview.hasPreselected
    ) {
      return
    }
    isLoadingTotalCleanupSnapshot = true
    viewModelScope.launch {
      try {
        val snapshot = scanController.getPreselectedCleanupRecordsBySession()
          .filterValues { it.isNotEmpty() }
        if (snapshot.isEmpty()) {
          pendingTotalCleanupBySession = null
          _uiState.update {
            it.copy(
              isTotalCleanupConfirmationVisible = false,
              pendingTotalCleanupOverview = null,
            )
          }
          return@launch
        }
        val records = snapshot.values.flatten()
        val mediaStoreCount = records.count {
          it.candidate.ruleId == SuperfluousRuleId.STALE_MEDIASTORE.ruleId
        }
        val fileRecords = records.filter {
          it.candidate.ruleId != SuperfluousRuleId.STALE_MEDIASTORE.ruleId
        }
        val frozenOverview = OverallCleanupOverview(
          totalCandidatesCount = state.cleanupOverview.totalCandidatesCount,
          totalCandidatesBytes = state.cleanupOverview.totalCandidatesBytes,
          preselectedCount = records.size,
          preselectedTrashCount = fileRecords.size,
          preselectedTrashBytes = fileRecords.sumOf { it.candidate.sizeBytes },
          preselectedMediaStoreCount = mediaStoreCount,
        )
        pendingTotalCleanupBySession = snapshot
        _uiState.update {
          it.copy(
            isTotalCleanupConfirmationVisible = true,
            pendingTotalCleanupOverview = frozenOverview,
          )
        }
      } catch (ce: CancellationException) {
        throw ce
      } catch (_: Throwable) {
        pendingTotalCleanupBySession = null
        _uiState.update {
          it.copy(
            isTotalCleanupConfirmationVisible = false,
            pendingTotalCleanupOverview = null,
            totalCleanupFeedback = CategoryResultsFeedback.Message(
              "Não foi possível preparar os itens selecionados para limpeza.",
            ),
          )
        }
      } finally {
        isLoadingTotalCleanupSnapshot = false
      }
    }
  }

  fun dismissTotalCleanupConfirmation() {
    pendingTotalCleanupBySession = null
    _uiState.update {
      it.copy(
        isTotalCleanupConfirmationVisible = false,
        pendingTotalCleanupOverview = null,
      )
    }
  }

  fun confirmTotalCleanup() {
    val current = _uiState.value
    if (!current.hasAllFilesAccess || isSubmittingTotalCleanup.value) return
    val groupedBySession = pendingTotalCleanupBySession
    pendingTotalCleanupBySession = null
    _uiState.update {
      it.copy(
        isTotalCleanupConfirmationVisible = false,
        pendingTotalCleanupOverview = null,
      )
    }
    if (groupedBySession.isNullOrEmpty()) {
      return
    }
    isSubmittingTotalCleanup.value = true

    viewModelScope.launch {
      try {
        val excludedPaths = try {
          preferencesRepository?.userExcludedPaths?.first().orEmpty()
            .mapNotNull { raw -> runCatching { Paths.get(raw) }.getOrNull() }
            .toSet()
        } catch (ce: CancellationException) {
          throw ce
        } catch (_: Throwable) {
          // Falha fechada: sem a lista de exceções do usuário, a limpeza em lote não é executada.
          _uiState.update {
            it.copy(
              totalCleanupFeedback = CategoryResultsFeedback.Message(
                "Não foi possível ler as pastas protegidas. A limpeza foi interrompida.",
              ),
            )
          }
          return@launch
        }

        var totalMovedCount = 0
        var totalMovedBytes = 0L
        var totalRepairedCount = 0
        var totalSkippedOrFailed = 0
        var lastErrorMessage: String? = null
        var anyFailed = false

        for ((sessionId, records) in groupedBySession) {
          if (records.isEmpty()) continue
          val result = trashController.runBatchCleanup(
            sessionId = sessionId,
            records = records,
            userExcludedPaths = excludedPaths,
          )
          if (!result.candidatesAlreadyRemovedFromRepo && result.cleanedCandidateIds.isNotEmpty()) {
            scanController.removeCleanedCandidates(sessionId, result.cleanedCandidateIds)
          }
          if (result.failed) {
            anyFailed = true
            lastErrorMessage = result.errorMessage
          } else {
            totalMovedCount += result.movedCount
            totalMovedBytes += result.movedBytes
            totalRepairedCount += result.repairedMediaStoreCount
            totalSkippedOrFailed += result.skippedOrFailedCount
          }
        }

        val feedback = if (anyFailed && totalMovedCount == 0 && totalRepairedCount == 0) {
          CategoryResultsFeedback.Message(
            lastErrorMessage ?: "Não foi possível concluir a limpeza em segundo plano.",
          )
        } else {
          CategoryResultsFeedback.CleanupDone(
            movedCount = totalMovedCount,
            movedBytes = totalMovedBytes,
            repairedMediaStoreCount = totalRepairedCount,
            skippedOrFailedCount = totalSkippedOrFailed,
          )
        }

        _uiState.update { it.copy(totalCleanupFeedback = feedback) }
      } finally {
        isSubmittingTotalCleanup.value = false
      }
    }
  }

  private suspend fun maybeOfferLegacyTrashCleanup() {
    val state = preferencesRepository?.legacyTrashPromptState?.first()
    if (state == LEGACY_TRASH_STATE_DONE) return
    val info = trashController.inspectLegacyTrash()
    if (info == null) {
      preferencesRepository?.setLegacyTrashPromptState(LEGACY_TRASH_STATE_DONE)
      return
    }
    _uiState.update { it.copy(legacyTrashInfo = info) }
  }

  fun confirmLegacyTrashCleanup() {
    _uiState.update { it.copy(legacyTrashInfo = null) }
    viewModelScope.launch {
      try {
        trashController.deleteLegacyTrash()
        preferencesRepository?.setLegacyTrashPromptState(LEGACY_TRASH_STATE_DONE)
      } catch (ce: CancellationException) {
        throw ce
      } catch (_: Throwable) {
        // Sem marcação de conclusão: a confirmação será solicitada novamente na próxima abertura.
        _uiState.update {
          it.copy(
            totalCleanupFeedback = CategoryResultsFeedback.Message(
              "Não foi possível remover a lixeira antiga. Ela será solicitada novamente na próxima abertura.",
            ),
          )
        }
      }
    }
  }

  /** Manter: fecha o diálogo sem registrar decisão. A pergunta volta na próxima abertura. */
  fun declineLegacyTrashCleanup() {
    _uiState.update { it.copy(legacyTrashInfo = null) }
  }

  fun clearTotalCleanupFeedback() {
    _uiState.update { it.copy(totalCleanupFeedback = null) }
  }

  fun pauseActiveScan() {
    val sessionId = _uiState.value.latestScanSession?.id ?: return
    viewModelScope.launch {
      scanController.pauseScan(sessionId)
    }
  }

  fun resumePausedScan() {
    val sessionId = _uiState.value.latestScanSession?.id ?: return
    viewModelScope.launch {
      scanController.resumeScan(sessionId)
    }
  }

  fun cancelActiveOrPausedScan() {
    val sessionId = _uiState.value.latestScanSession?.id ?: return
    viewModelScope.launch {
      scanController.cancelScan(sessionId)
    }
  }

  fun clearScanActionMessage() {
    _uiState.update { it.copy(scanActionMessage = null) }
  }

  fun createAllFilesAccessIntent(): Intent = permissionChecker.createAllFilesAccessIntent()

  class Factory(
    private val permissionChecker: PermissionChecker,
    private val scanController: ScanController,
    private val trashController: TrashController,
    private val installedAppsRepository: InstalledAppsRepository? = null,
    private val preferencesRepository: AppPreferencesRepository? = null,
  ) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T =
      HomeViewModel(
        permissionChecker = permissionChecker,
        scanController = scanController,
        trashController = trashController,
        installedAppsRepository = installedAppsRepository,
        preferencesRepository = preferencesRepository,
      ) as T
  }
}

internal const val LEGACY_TRASH_STATE_DONE = "DONE"
