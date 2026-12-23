package com.matheus.trakvion.ui.session

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.matheus.trakvion.TrakvionApplication
import com.matheus.trakvion.cover.OnlineCoverFinder

/** Cria o [SessionViewModel] com o controlador da Application (um por processo). */
val SessionViewModelFactory: ViewModelProvider.Factory = viewModelFactory {
    initializer {
        val application = checkNotNull(this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY])
        val app = application as TrakvionApplication
        app.cleanUpCovers()
        app.warmUpMetronomeVoices()
        SessionViewModel(app.playback, app.waveforms.current, app.covers, OnlineCoverFinder())
    }
}
