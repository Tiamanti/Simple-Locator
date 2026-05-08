package com.example.simplelocator.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.example.simplelocator.data.PositionFix
import com.example.simplelocator.gnss.GnssRepository
import kotlinx.coroutines.flow.StateFlow

class LocationViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = GnssRepository(application)

    /** Observed by the UI to render the current position and satellite data. */
    val positionFix: StateFlow<PositionFix> = repository.state

    /** Call once ACCESS_FINE_LOCATION has been granted. */
    fun startTracking() = repository.start()

    override fun onCleared() {
        super.onCleared()
        repository.stop()
    }
}
