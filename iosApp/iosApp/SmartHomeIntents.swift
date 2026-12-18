import AppIntents
import ComposeApp

// Siri / Shortcuts / Spotlight integration via the AppIntents framework (iOS 16+; donate() iOS 17+).
// Every intent forwards into shared Kotlin code through DeepLinkRouter, so the same
// repository (Mock or Live) and the same command engine handle the request.
//
//   "Hey Siri, Movie Night in HomeCore"
//   "Hey Siri, turn on Living Room Light with HomeCore"
//   "Hey Siri, tell HomeCore set AC to 22"

// MARK: - Entities

struct SceneEntity: AppEntity, Identifiable {
    static var typeDisplayRepresentation: TypeDisplayRepresentation = "Scene"
    static var defaultQuery = SceneQuery()

    var id: String
    var title: String
    var displayRepresentation: DisplayRepresentation { DisplayRepresentation(title: "\(title)") }

    static let all: [SceneEntity] = [
        SceneEntity(id: "good_morning", title: "Good Morning"),
        SceneEntity(id: "movie_night", title: "Movie Night"),
        SceneEntity(id: "away_mode", title: "Away Mode"),
        SceneEntity(id: "good_night", title: "Good Night"),
    ]
}

struct SceneQuery: EntityQuery {
    func entities(for identifiers: [String]) async throws -> [SceneEntity] {
        SceneEntity.all.filter { identifiers.contains($0.id) }
    }
    func suggestedEntities() async throws -> [SceneEntity] { SceneEntity.all }
}

struct DeviceEntity: AppEntity, Identifiable {
    static var typeDisplayRepresentation: TypeDisplayRepresentation = "Device"
    static var defaultQuery = DeviceQuery()

    var id: String
    var title: String
    var displayRepresentation: DisplayRepresentation { DisplayRepresentation(title: "\(title)") }

    static let all: [DeviceEntity] = [
        DeviceEntity(id: "light_living", title: "Living Room Light"),
        DeviceEntity(id: "ac_living", title: "Living Room AC"),
        DeviceEntity(id: "plug_tv", title: "TV Plug"),
        DeviceEntity(id: "light_bedroom", title: "Bedroom Lamp"),
        DeviceEntity(id: "ac_bedroom", title: "Bedroom AC"),
        DeviceEntity(id: "plug_kettle", title: "Kettle"),
        DeviceEntity(id: "light_kitchen", title: "Kitchen Light"),
        DeviceEntity(id: "plug_coffee", title: "Coffee Maker"),
    ]
}

struct DeviceQuery: EntityQuery {
    func entities(for identifiers: [String]) async throws -> [DeviceEntity] {
        DeviceEntity.all.filter { identifiers.contains($0.id) }
    }
    func suggestedEntities() async throws -> [DeviceEntity] { DeviceEntity.all }
}

// MARK: - Intents

struct RunSceneIntent: AppIntent {
    static var title: LocalizedStringResource = "Run Scene"
    static var description = IntentDescription("Activates a HomeCore scene.")
    static var openAppWhenRun: Bool = true

    @Parameter(title: "Scene") var scene: SceneEntity

    @MainActor
    func perform() async throws -> some IntentResult & ProvidesDialog {
        _ = MainViewControllerKt.handleDeepLink(url: "homecore://scene/\(scene.id)")
        return .result(dialog: "Running \(scene.title)")
    }
}

struct SetDevicePowerIntent: AppIntent {
    static var title: LocalizedStringResource = "Turn Device On or Off"
    static var openAppWhenRun: Bool = true

    @Parameter(title: "Device") var device: DeviceEntity
    @Parameter(title: "Turn on", default: true) var turnOn: Bool

    @MainActor
    func perform() async throws -> some IntentResult & ProvidesDialog {
        _ = MainViewControllerKt.handleDeepLink(url: "homecore://device/\(device.id)/\(turnOn ? "on" : "off")")
        return .result(dialog: "\(device.title) \(turnOn ? "on" : "off")")
    }
}

/// Free-text command — parsed by the shared bilingual VoiceCommandHandler (English + Arabic).
struct RunCommandIntent: AppIntent {
    static var title: LocalizedStringResource = "Send Home Command"
    static var openAppWhenRun: Bool = true

    @Parameter(title: "Command") var command: String

    @MainActor
    func perform() async throws -> some IntentResult & ProvidesDialog {
        let encoded = command.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? command
        _ = MainViewControllerKt.handleDeepLink(url: "homecore://command?text=\(encoded)")
        return .result(dialog: "OK")
    }
}

// MARK: - Siri phrases (no setup needed by the user)

struct HomeCoreShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(
            intent: RunSceneIntent(),
            phrases: [
                "Run \(\.$scene) in \(.applicationName)",
                "\(\.$scene) in \(.applicationName)",
                "Activate \(\.$scene) with \(.applicationName)",
            ],
            shortTitle: "Run Scene",
            systemImageName: "sparkles"
        )
        AppShortcut(
            intent: SetDevicePowerIntent(),
            phrases: [
                "Turn on \(\.$device) with \(.applicationName)",
                "Toggle \(\.$device) in \(.applicationName)",
            ],
            shortTitle: "Device Power",
            systemImageName: "power"
        )
        AppShortcut(
            intent: RunCommandIntent(),
            phrases: ["Tell \(.applicationName) a command"],
            shortTitle: "Home Command",
            systemImageName: "mic"
        )
    }
}
