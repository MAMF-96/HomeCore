import Foundation
import Speech
import AVFoundation
import ComposeApp

/// SFSpeechRecognizer implementation of the Kotlin `SpeechRecognizerBridge` protocol (iosMain).
final class SpeechRecognizerBridgeImpl: NSObject, SpeechRecognizerBridge {
    static let shared = SpeechRecognizerBridgeImpl()

    private let audioEngine = AVAudioEngine()
    private var request: SFSpeechAudioBufferRecognitionRequest?
    private var task: SFSpeechRecognitionTask?

    func start(languageTag: String, listener: SpeechListener) {
        SFSpeechRecognizer.requestAuthorization { status in
            AVAudioApplication.requestRecordPermission { granted in
                DispatchQueue.main.async {
                    guard status == .authorized, granted else {
                        listener.onError(message: "Speech or microphone permission denied")
                        return
                    }
                    self.begin(languageTag: languageTag, listener: listener)
                }
            }
        }
    }

    private func begin(languageTag: String, listener: SpeechListener) {
        stop()
        guard let recognizer = SFSpeechRecognizer(locale: Locale(identifier: languageTag)), recognizer.isAvailable else {
            listener.onError(message: "Speech recognizer unavailable for \(languageTag)")
            return
        }
        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.record, mode: .measurement, options: .duckOthers)
            try session.setActive(true, options: .notifyOthersOnDeactivation)

            let request = SFSpeechAudioBufferRecognitionRequest()
            request.shouldReportPartialResults = true
            if recognizer.supportsOnDeviceRecognition { request.requiresOnDeviceRecognition = true }
            self.request = request

            let input = audioEngine.inputNode
            let format = input.outputFormat(forBus: 0)
            input.removeTap(onBus: 0)
            input.installTap(onBus: 0, bufferSize: 1024, format: format) { buffer, _ in
                request.append(buffer)
            }
            audioEngine.prepare()
            try audioEngine.start()
            listener.onListening()

            task = recognizer.recognitionTask(with: request) { [weak self] result, error in
                if let result = result {
                    let text = result.bestTranscription.formattedString
                    if result.isFinal {
                        listener.onFinal(text: text)
                        self?.stop()
                    } else {
                        listener.onPartial(text: text)
                    }
                } else if let error = error {
                    listener.onError(message: error.localizedDescription)
                    self?.stop()
                }
            }
        } catch {
            listener.onError(message: error.localizedDescription)
            stop()
        }
    }

    func stop() {
        if audioEngine.isRunning {
            audioEngine.stop()
            audioEngine.inputNode.removeTap(onBus: 0)
        }
        request?.endAudio()
        task?.finish()
        request = nil
        task = nil
    }
}

/// Donates scenes/devices so Siri can suggest them; AppShortcuts in SmartHomeIntents.swift cover phrases.
final class SiriShortcutDonorImpl: NSObject, SiriShortcutDonor {
    static let shared = SiriShortcutDonorImpl()

    func donateScene(sceneId: String, title: String) {
        let intent = RunSceneIntent()
        intent.scene = SceneEntity(id: sceneId, title: title)
        Task { try? await intent.donate() }
    }

    func donateDevice(deviceId: String, title: String) {
        let intent = SetDevicePowerIntent()
        intent.device = DeviceEntity(id: deviceId, title: title)
        intent.turnOn = true
        Task { try? await intent.donate() }
    }
}
