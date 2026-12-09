package com.pico.ps5stream.platform

import android.app.Application
import com.pico.ps5stream.stream.Ps5StreamCoordinator
import com.pico.ps5stream.ui.ps5StreamMainApp
import com.pico.spatial.ui.foundation.dsl.launch

class SpatialApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Ps5StreamCoordinator.init(this)
        launch(::ps5StreamMainApp)
    }
}
