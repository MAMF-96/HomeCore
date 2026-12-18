package com.homecore.smarthome

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.homecore.smarthome.di.AppContainer
import com.homecore.smarthome.platform.DeepLinkRouter
import com.homecore.smarthome.platform.DesktopPlatformServices
import com.homecore.smarthome.ui.App

fun main(args: Array<String>) {
    // `HomeCore homecore://scene/movie_night` works from scripts / OS URL handlers.
    args.firstOrNull { it.startsWith("homecore://") }?.let(DeepLinkRouter::handle)
    val container = AppContainer(DesktopPlatformServices())
    application {
        Window(
            onCloseRequest = ::exitApplication,
            title = "HomeCore",
            state = rememberWindowState(size = DpSize(1320.dp, 860.dp)),
        ) {
            window.minimumSize = java.awt.Dimension(420, 640)
            App(container)
        }
    }
}
