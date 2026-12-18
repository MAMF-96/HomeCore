import SwiftUI
import ComposeApp

@main
struct iOSApp: App {
    var body: some Scene {
        WindowGroup {
            ContentView()
                .ignoresSafeArea()   // Compose handles safe-area insets itself (WindowInsets.safeDrawing)
                .onOpenURL { url in
                    // homecore://scene/movie_night, homecore://device/light_living/on, ...
                    _ = MainViewControllerKt.handleDeepLink(url: url.absoluteString)
                }
        }
    }
}
