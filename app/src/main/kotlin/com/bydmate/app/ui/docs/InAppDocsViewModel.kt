package com.bydmate.app.ui.docs

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bydmate.app.data.docs.ChangelogDoc
import com.bydmate.app.data.docs.DocLanguage
import com.bydmate.app.data.docs.GuideDoc
import com.bydmate.app.data.docs.InAppDocsRepository
import com.bydmate.app.data.local.LocalePreferences
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Loading state for an in-app bundled documentation screen. */
sealed interface DocsUiState<out T> {
    data object Loading : DocsUiState<Nothing>
    data class Ready<T>(val doc: T) : DocsUiState<T>
    data object Error : DocsUiState<Nothing>
}

@HiltViewModel
class InAppDocsViewModel @Inject constructor(
    private val repository: InAppDocsRepository,
    @ApplicationContext context: Context,
) : ViewModel() {

    private val _docLanguage = MutableStateFlow(
        DocLanguage.forAppLanguage(LocalePreferences(context).getLanguage()),
    )
    val docLanguage: StateFlow<DocLanguage> = _docLanguage.asStateFlow()

    private val _changelogState = MutableStateFlow<DocsUiState<ChangelogDoc>>(DocsUiState.Loading)
    val changelogState: StateFlow<DocsUiState<ChangelogDoc>> = _changelogState.asStateFlow()

    private val _guideState = MutableStateFlow<DocsUiState<GuideDoc>>(DocsUiState.Loading)
    val guideState: StateFlow<DocsUiState<GuideDoc>> = _guideState.asStateFlow()

    private var changelogRequested = false
    private var guideRequested = false
    private var changelogLoadedLang: DocLanguage? = null
    private var guideLoadedLang: DocLanguage? = null
    private var changelogJob: Job? = null
    private var guideJob: Job? = null

    fun ensureChangelogLoaded() {
        changelogRequested = true
        val lang = _docLanguage.value
        if (changelogLoadedLang == lang && (_changelogState.value is DocsUiState.Ready || changelogJob?.isActive == true)) {
            return
        }
        loadChangelog(lang)
    }

    fun ensureGuideLoaded() {
        guideRequested = true
        val lang = _docLanguage.value
        if (guideLoadedLang == lang && (_guideState.value is DocsUiState.Ready || guideJob?.isActive == true)) {
            return
        }
        loadGuide(lang)
    }

    fun setDocLanguage(lang: DocLanguage) {
        if (_docLanguage.value == lang) return
        _docLanguage.value = lang
        if (changelogRequested) {
            loadChangelog(lang)
        }
        if (guideRequested) {
            loadGuide(lang)
        }
    }

    fun retryChangelog() {
        changelogRequested = true
        loadChangelog(_docLanguage.value)
    }

    fun retryGuide() {
        guideRequested = true
        loadGuide(_docLanguage.value)
    }

    private fun loadChangelog(lang: DocLanguage) {
        changelogJob?.cancel()
        changelogLoadedLang = lang
        _changelogState.value = DocsUiState.Loading
        changelogJob = viewModelScope.launch {
            val doc = repository.loadChangelog(lang)
            _changelogState.value = if (doc.releases.isEmpty()) {
                DocsUiState.Error
            } else {
                DocsUiState.Ready(doc)
            }
        }
    }

    private fun loadGuide(lang: DocLanguage) {
        guideJob?.cancel()
        guideLoadedLang = lang
        _guideState.value = DocsUiState.Loading
        guideJob = viewModelScope.launch {
            val doc = repository.loadGuide(lang)
            _guideState.value = if (doc.sections.isEmpty()) {
                DocsUiState.Error
            } else {
                DocsUiState.Ready(doc)
            }
        }
    }
}
