package com.homecore.smarthome

import androidx.compose.ui.window.ComposeUIViewController
import com.homecore.smarthome.di.AppContainer
import com.homecore.smarthome.platform.DeepLinkRouter
import com.homecore.smarthome.platform.IosPlatformServices
import com.homecore.smarthome.platform.SiriShortcutDonor
import com.homecore.smarthome.platform.SpeechRecognizerBridge
import com.homecore.smarthome.ui.App
import platform.UIKit.UIViewController

private var container: AppContainer? = null

/** Called once from Swift (ContentView) with the native bridges. */
fun MainViewController(speech: SpeechRecognizerBridge?, siri: SiriShortcutDonor?): UIViewController {
    val c = container ?: AppContainer(IosPlatformServices(speech, siri)).also { container = it }
    return ComposeUIViewController { App(c) }
}

/** Entry point for AppIntents, Siri Shortcuts and `homecore://` URLs (onOpenURL). */
fun handleDeepLink(url: String): Boolean = DeepLinkRouter.handle(url)
