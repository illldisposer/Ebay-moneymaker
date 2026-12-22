package com.example.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.api.EbayItem
import com.example.data.local.AppDatabase
import com.example.data.local.entity.BotSettingEntity
import com.example.data.local.entity.MatchEntity
import com.example.data.local.entity.SystemLogEntity
import com.example.data.repository.EbayBotRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class BotUiState(
    val matches: List<MatchEntity> = emptyList(),
    val reviewQueue: List<MatchEntity> = emptyList(),
    val reviewCount: Int = 0,
    val logs: List<SystemLogEntity> = emptyList(),
    val settings: BotSettingEntity = BotSettingEntity(),
    val isScanning: Boolean = false,
    val scanProgress: String? = null,
    val isTestingConnections: Boolean = false,
    val connectionTestResult: String? = null,
    val logFilter: String = "ALL",
    val notificationBanner: String? = null,
    val isErrorNotification: Boolean = false
)

data class EbayTestState(
    val isRunning: Boolean = false,
    val query: String = "",
    val items: List<EbayItem> = emptyList(),
    val error: String? = null
)

class EbayBotViewModel(application: Application) : AndroidViewModel(application) {
    private val database = AppDatabase.getDatabase(application)
    private val repository = EbayBotRepository(database, application.applicationContext)

    private val _isScanning = MutableStateFlow(false)
    private val _scanProgress = MutableStateFlow<String?>(null)
    private val _isTesting = MutableStateFlow(false)
    private val _connectionResult = MutableStateFlow<String?>(null)
    private val _logFilter = MutableStateFlow("ALL")
    private val _notificationBanner = MutableStateFlow<String?>(null)
    private val _isErrorNotification = MutableStateFlow(false)

    private var scanJob: Job? = null

    val uiState: StateFlow<BotUiState> = combine(
        repository.scannerMatches,
        repository.reviewQueue,
        repository.reviewCount,
        repository.allLogs,
        repository.settings,
        _isScanning,
        _scanProgress,
        _isTesting,
        _connectionResult,
        _logFilter,
        _notificationBanner,
        _isErrorNotification
    ) { args: Array<Any?> ->
        @Suppress("UNCHECKED_CAST")
        val matches = (args[0] as? List<MatchEntity>) ?: emptyList()
        @Suppress("UNCHECKED_CAST")
        val review = (args[1] as? List<MatchEntity>) ?: emptyList()
        val reviewCount = (args[2] as? Int) ?: 0
        @Suppress("UNCHECKED_CAST")
        val logs = (args[3] as? List<SystemLogEntity>) ?: emptyList()
        val settings = (args[4] as? BotSettingEntity) ?: BotSettingEntity()
        val isScanning = (args[5] as? Boolean) ?: false
        val progress = args[6] as? String
        val isTesting = (args[7] as? Boolean) ?: false
        val connResult = args[8] as? String
        val logF = (args[9] as? String) ?: "ALL"
        val notif = args[10] as? String
        val isErr = (args[11] as? Boolean) ?: false

        val filteredLogs = when (logF) {
            "SCAN" -> logs.filter { it.eventType == "SCAN" || it.eventType == "MATCH" }
            "REVIEW" -> logs.filter { it.eventType == "REVIEW" || it.eventType == "THRESHOLD" }
            "CONNECTION" -> logs.filter { it.eventType == "CONNECTION" }
            "ERROR" -> logs.filter { it.isError }
            else -> logs
        }

        BotUiState(
            matches = matches,
            reviewQueue = review,
            reviewCount = reviewCount,
            logs = filteredLogs,
            settings = settings,
            isScanning = isScanning,
            scanProgress = progress,
            isTestingConnections = isTesting,
            connectionTestResult = connResult,
            logFilter = logF,
            notificationBanner = notif,
            isErrorNotification = isErr
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = BotUiState()
    )

    fun startScan() {
        if (_isScanning.value) return
        scanJob = viewModelScope.launch {
            _isScanning.value = true
            _scanProgress.value = "Scan startet …"
            try {
                val result = repository.runScan { progress -> _scanProgress.value = progress }
                showNotification("✓ Scan fertig: ${result.message}", isError = false)
            } catch (e: CancellationException) {
                showNotification("Scan gestoppt.", isError = false)
            } catch (e: Exception) {
                showNotification("Scan fehlgeschlagen: ${e.message}", isError = true)
            } finally {
                _isScanning.value = false
                _scanProgress.value = null
            }
        }
    }

    fun stopScan() {
        scanJob?.cancel()
    }

    private val _ebayTest = MutableStateFlow(EbayTestState())
    val ebayTest: StateFlow<EbayTestState> = _ebayTest

    fun runEbayTest(query: String) {
        if (_ebayTest.value.isRunning || query.isBlank()) return
        viewModelScope.launch {
            _ebayTest.value = EbayTestState(isRunning = true, query = query.trim())
            try {
                val items = repository.ebayOnlySearch(query)
                _ebayTest.value = EbayTestState(query = query.trim(), items = items,
                    error = if (items.isEmpty()) "Keine Treffer für „${query.trim()}“." else null)
            } catch (e: Exception) {
                _ebayTest.value = EbayTestState(query = query.trim(), error = e.message ?: "Unbekannter Fehler")
            }
        }
    }

    fun clearEbayTest() {
        _ebayTest.value = EbayTestState()
    }

    fun decideMatch(id: Long, keep: Boolean) {
        viewModelScope.launch {
            val thresholdMsg = repository.decideMatch(id, keep)
            if (thresholdMsg != null) {
                showNotification("🎯 $thresholdMsg", isError = false)
            }
        }
    }

    fun clearUndecided() {
        viewModelScope.launch {
            val n = repository.clearUndecided()
            showNotification("$n offene Treffer entfernt. Entscheidungen bleiben gespeichert.", isError = false)
        }
    }

    fun testConnections() {
        if (_isTesting.value) return
        viewModelScope.launch {
            _isTesting.value = true
            _connectionResult.value = null
            try {
                _connectionResult.value = repository.testConnections()
            } catch (e: Exception) {
                _connectionResult.value = "Test fehlgeschlagen: ${e.message}"
            } finally {
                _isTesting.value = false
            }
        }
    }

    fun setLogFilter(filter: String) {
        _logFilter.value = filter
    }

    fun updateSettings(newSettings: BotSettingEntity) {
        viewModelScope.launch {
            repository.updateSettings(newSettings)
            showNotification("Einstellungen gespeichert.", isError = false)
        }
    }

    fun clearLogs() {
        viewModelScope.launch {
            repository.clearLogs()
            showNotification("Systemprotokoll geleert.", isError = false)
        }
    }

    fun showNotification(message: String, isError: Boolean = false) {
        if (!isError && !uiState.value.settings.notificationsEnabled) return
        _notificationBanner.value = message
        _isErrorNotification.value = isError
    }

    fun dismissNotification() {
        _notificationBanner.value = null
    }

    // --- eBay-Login + Listing-Aktionen ---

    private val _ebayAuthUrl = MutableStateFlow<String?>(null)
    val ebayAuthUrl: StateFlow<String?> = _ebayAuthUrl

    private val _listingActionIds = MutableStateFlow<Set<Long>>(emptySet())
    val listingActionIds: StateFlow<Set<Long>> = _listingActionIds

    fun startEbayLogin() {
        viewModelScope.launch {
            try {
                _ebayAuthUrl.value = repository.ebayAuthorizeUrl()
            } catch (e: Exception) {
                showNotification("eBay-Login konnte nicht gestartet werden: ${e.message}", isError = true)
            }
        }
    }

    fun clearEbayAuthUrl() {
        _ebayAuthUrl.value = null
    }

    fun submitEbayAuthCode(code: String) {
        if (code.isBlank()) return
        viewModelScope.launch {
            try {
                repository.connectEbayLogin(code.trim())
                showNotification("eBay-Login verbunden.", isError = false)
            } catch (e: Exception) {
                showNotification("eBay-Login fehlgeschlagen: ${e.message}", isError = true)
            }
        }
    }

    fun generateListing(matchId: Long) {
        if (matchId in _listingActionIds.value) return
        viewModelScope.launch {
            _listingActionIds.value = _listingActionIds.value + matchId
            try {
                repository.generateListing(matchId)
                showNotification("Titel/Bild generiert.", isError = false)
            } catch (e: Exception) {
                showNotification("Generieren fehlgeschlagen: ${e.message}", isError = true)
            } finally {
                _listingActionIds.value = _listingActionIds.value - matchId
            }
        }
    }

    fun publishToEbay(matchId: Long) {
        if (matchId in _listingActionIds.value) return
        viewModelScope.launch {
            _listingActionIds.value = _listingActionIds.value + matchId
            try {
                repository.publishToEbay(matchId)
                showNotification("Bei eBay eingestellt.", isError = false)
            } catch (e: Exception) {
                showNotification("Einstellen fehlgeschlagen: ${e.message}", isError = true)
            } finally {
                _listingActionIds.value = _listingActionIds.value - matchId
            }
        }
    }
}
