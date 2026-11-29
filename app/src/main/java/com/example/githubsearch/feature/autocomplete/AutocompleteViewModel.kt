package com.example.githubsearch.feature.autocomplete

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.githubsearch.core.data.DataResult
import com.example.githubsearch.core.data.GithubSearchRepository
import com.example.githubsearch.core.model.SearchItem
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

internal const val DEBOUNCE_MILLIS = 300L

private data class SearchRequest(val id: Long, val query: String)
private data class SearchResponse(
    val requestId: Long,
    val result: DataResult<List<SearchItem>>?,
)

@HiltViewModel
class AutocompleteViewModel @Inject constructor(
    private val repository: GithubSearchRepository,
) : ViewModel() {

    private val searchRequest = MutableStateFlow(SearchRequest(id = 0L, query = ""))
    private var nextRequestId = 1L

    private val _uiState = MutableStateFlow(AutocompleteUiState())
    val uiState: StateFlow<AutocompleteUiState> = _uiState.asStateFlow()

    private val _effects = Channel<AutocompleteEffect>(Channel.BUFFERED)
    val effects: Flow<AutocompleteEffect> = _effects.receiveAsFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val searchResults: Flow<SearchResponse?> =
        searchRequest
            .mapLatest { request ->
                // mapLatest cancels this entire transformation immediately on a new request.
                if (!isSearchable(request.query)) {
                    SearchResponse(request.id, null)
                } else {
                    delay(DEBOUNCE_MILLIS)
                    SearchResponse(request.id, repository.search(request.query))
                }
            }

    init {
        viewModelScope.launch {
            searchResults.collect { response ->
                if (response != null && response.requestId == searchRequest.value.id) {
                    _uiState.update { it.applying(response.result.toOutcome()) }
                }
            }
        }
    }

    fun onQueryChange(value: String) {
        val normalized = value.trim()
        val currentRequest = searchRequest.value
        val normalizedChanged = normalized != currentRequest.query

        if (normalizedChanged) {
            searchRequest.value = SearchRequest(id = nextRequestId++, query = normalized)
        }

        _uiState.update { state ->
            val updated = state.copy(query = value)
            when {
                !isSearchable(normalized) -> updated.applying(SearchOutcome.Idle)
                normalizedChanged -> updated.applying(SearchOutcome.Loading)
                else -> updated
            }
        }
    }

    fun onRetry() {
        if (!_uiState.value.canSearch) return
        _uiState.update { it.applying(SearchOutcome.Loading) }
        searchRequest.value = SearchRequest(
            id = nextRequestId++,
            query = _uiState.value.query.trim(),
        )
    }

    fun onItemClick(item: SearchItem) {
        _effects.trySend(AutocompleteEffect.OpenUrl(item.htmlUrl))
    }
}

/**
 * A phase of the search pipeline. [AutocompleteUiState.applying] is the one place that says what
 * each phase does to the visible state, so the synchronous updates in [AutocompleteViewModel] and
 * the asynchronous ones from [AutocompleteViewModel.searchResults] can't drift apart from each
 * other.
 */
private sealed interface SearchOutcome {
    data object Idle : SearchOutcome
    data object Loading : SearchOutcome
    data class Success(val results: List<SearchItem>) : SearchOutcome
    data class Failure(val error: AutocompleteError) : SearchOutcome
}

private fun DataResult<List<SearchItem>>?.toOutcome(): SearchOutcome = when (this) {
    null -> SearchOutcome.Idle
    is DataResult.Success -> SearchOutcome.Success(data)
    is DataResult.Failure -> SearchOutcome.Failure(error.toAutocompleteError())
}

private fun AutocompleteUiState.applying(outcome: SearchOutcome): AutocompleteUiState =
    when (outcome) {
        SearchOutcome.Idle -> copy(isLoading = false, results = emptyList(), error = null)
        SearchOutcome.Loading -> copy(isLoading = true, results = emptyList(), error = null)
        is SearchOutcome.Success -> copy(isLoading = false, results = outcome.results, error = null)
        is SearchOutcome.Failure -> copy(isLoading = false, results = emptyList(), error = outcome.error)
    }
