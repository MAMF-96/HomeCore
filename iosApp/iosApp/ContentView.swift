import SwiftUI
import UIKit
import ComposeApp

/// Hosts the shared Compose Multiplatform UI.
struct ComposeView: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        MainViewControllerKt.MainViewController(
            speech: SpeechRecognizerBridgeImpl.shared,
            siri: SiriShortcutDonorImpl.shared
        )
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}

struct ContentView: View {
    var body: some View {
        ComposeView()
            .ignoresSafeArea(.keyboard)
            .preferredColorScheme(.dark)
    }
}
