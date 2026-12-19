package com.homecore.smarthome

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import com.homecore.smarthome.platform.DeepLinkRouter
import com.homecore.smarthome.ui.App

class MainActivity : ComponentActivity() {
    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        val app = application as HomeCoreApplication
        app.micPermissionRequester = { micPermission.launch(Manifest.permission.RECORD_AUDIO) }
        app.notificationPermissionRequester = {
            if (Build.VERSION.SDK_INT >= 33) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        handleIntent(intent)
        setContent { App(app.container) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** Deep links from shortcuts.xml / App Actions / dynamic shortcuts. */
    private fun handleIntent(intent: Intent?) {
        val data = intent?.data?.toString() ?: return
        DeepLinkRouter.handle(data)
    }

    override fun onDestroy() {
        (application as HomeCoreApplication).micPermissionRequester = null
        (application as HomeCoreApplication).notificationPermissionRequester = null
        super.onDestroy()
    }
}
