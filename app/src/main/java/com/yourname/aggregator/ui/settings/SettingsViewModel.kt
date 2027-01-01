package com.yourname.aggregator.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.yourname.aggregator.data.local.PreferenceDao
import com.yourname.aggregator.data.local.PreferenceEntity
import com.yourname.aggregator.data.providers.ProviderRegistry
import com.yourname.aggregator.data.repository.VideoRepository
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class ProviderDiagnostic(
    val providerId: String,
    val displayName: String,
    val isTesting: Boolean = false,
    val statusMessage: String = "Not tested",
    val isSuccess: Boolean? = null
)

class SettingsViewModel(
    private val preferenceDao: PreferenceDao,
    private val providerRegistry: ProviderRegistry,
    private val repository: VideoRepository
) : ViewModel() {

    val keywords: StateFlow<List<PreferenceEntity>> = preferenceDao.observeKeywords()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val viewedCount: StateFlow<Int> = repository.observeViewedIds()
        .map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    private val _newKeyword = MutableStateFlow("")
    val newKeyword: StateFlow<String> = _newKeyword.asStateFlow()

    private val _diagnostics = MutableStateFlow(
        providerRegistry.getAll().map {
            ProviderDiagnostic(providerId = it.id, displayName = it.displayName)
        }
    )
    val diagnostics: StateFlow<List<ProviderDiagnostic>> = _diagnostics.asStateFlow()

    fun onNewKeywordChange(value: String) {
        _newKeyword.value = value
    }

    fun addKeyword() {
        val clean = _newKeyword.value.trim()
        if (clean.isEmpty()) return

        viewModelScope.launch {
            preferenceDao.insertKeyword(PreferenceEntity(keyword = clean))
            _newKeyword.value = ""
        }
    }

    fun removeKeyword(keyword: String) {
        viewModelScope.launch {
            preferenceDao.deleteKeyword(keyword)
        }
    }

    fun clearViewedHistory() {
        viewModelScope.launch {
            repository.clearViewedHistory()
        }
    }

    fun testAllProviders() {
        viewModelScope.launch {
            val providers = providerRegistry.getAll()
            _diagnostics.value = providers.map {
                ProviderDiagnostic(
                    providerId = it.id,
                    displayName = it.displayName,
                    isTesting = true,
                    statusMessage = "Testing trending & search..."
                )
            }

            coroutineScope {
                providers.map { provider ->
                    async {
                        val start = System.currentTimeMillis()
                        val trendingResult = runCatching {
                            withTimeoutOrNull(8_000L) {
                                provider.getTrending(page = 1)
                            }
                        }
                        val searchResult = runCatching {
                            withTimeoutOrNull(8_000L) {
                                provider.search(query = "small", page = 1)
                            }
                        }
                        val elapsed = System.currentTimeMillis() - start

                        val trendingStatus = formatResultLabel("Trending", trendingResult)
                        val searchStatus = formatResultLabel("Search", searchResult)

                        val trendingOk = !trendingResult.getOrNull().isNullOrEmpty()
                        val searchOk = !searchResult.getOrNull().isNullOrEmpty()

                        val updated = ProviderDiagnostic(
                            providerId = provider.id,
                            displayName = provider.displayName,
                            isTesting = false,
                            statusMessage = "$trendingStatus • $searchStatus (${elapsed}ms)",
                            isSuccess = trendingOk && searchOk
                        )

                        _diagnostics.update { list ->
                            list.map { if (it.providerId == provider.id) updated else it }
                        }
                    }
                }.awaitAll()
            }
        }
    }

    private fun formatResultLabel(
        label: String,
        result: Result<List<com.yourname.aggregator.core.model.VideoItem>?>
    ): String {
        val items = result.getOrNull()
        return when {
            result.isFailure -> "$label ERR: ${result.exceptionOrNull()?.message ?: "Failed"}"
            items == null -> "$label TIMEOUT"
            items.isEmpty() -> "$label 0 items"
            else -> "$label ${items.size}"
        }
    }

    class Factory(
        private val preferenceDao: PreferenceDao,
        private val providerRegistry: ProviderRegistry,
        private val repository: VideoRepository
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return SettingsViewModel(preferenceDao, providerRegistry, repository) as T
        }
    }
}
