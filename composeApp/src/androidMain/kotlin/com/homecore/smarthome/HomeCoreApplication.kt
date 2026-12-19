package com.homecore.smarthome

import android.app.Application
import com.homecore.smarthome.di.AppContainer
import com.homecore.smarthome.platform.AndroidPlatformServices
import com.homecore.smarthome.platform.LanNetworkBinder

class HomeCoreApplication : Application() {
    /** Activity registers itself here so the shared VoiceInput can ask for RECORD_AUDIO. */
    var micPermissionRequester: (() -> Unit)? = null

    val container: AppContainer by lazy {
        AppContainer(AndroidPlatformServices(this) { micPermissionRequester?.invoke() })
    }

    override fun onCreate() {
        super.onCreate()
        com.homecore.smarthome.media.AndroidAppContext.context = applicationContext
        LanNetworkBinder.start(this)
    }
}
