package com.homecore.smarthome

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.ComposeViewport
import com.homecore.smarthome.di.AppContainer
import com.homecore.smarthome.platform.DeepLinkRouter
import com.homecore.smarthome.platform.WebPlatformServices
import com.homecore.smarthome.ui.App
import kotlinx.browser.document
import kotlinx.browser.window

@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    // `https://host/#homecore://scene/movie_night` opens a deep link, like the desktop CLI argument.
    window.location.hash.removePrefix("#").takeIf { it.startsWith("homecore://") }?.let(DeepLinkRouter::handle)
    val container = AppContainer(WebPlatformServices())
    document.getElementById("loading")?.remove()
    ComposeViewport(document.body!!) { App(container) }
}
