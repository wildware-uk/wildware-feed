import CoreSpotlight
#if COMPOSE_APP
import ComposeApp
#else
import Shared
#endif
import SwiftUI

@main
struct AgentsApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate
    @StateObject private var model = AppModel.shared
    @Environment(\.scenePhase) private var scenePhase

    // ComposeApp exports a `Scene` of its own, so name SwiftUI's.
    var body: some SwiftUI.Scene {
        WindowGroup {
            RootView()
                .environmentObject(model)
                .onOpenURL { url in
                    // agents://invite?server=…&token=…, from an invite's page: the join screen, filled in.
                    if DeepLink.isInvite(url) {
                        _ = model.navigator.openInvite(link: url.absoluteString)
                    } else if let path = DeepLink.path(from: url) {
                        model.open(path: path)
                    }
                }
                // Launch, as well as each return to the app below, so search knows the latest.
                .task { if model.isLinked { await SpotlightIndexer.refresh() } }
                .onContinueUserActivity(CSSearchableItemActionType) { activity in
                    if let path = SpotlightIndexer.path(from: activity) { model.open(path: path) }
                }
        }
        .onChange(of: scenePhase) { _, phase in
            guard model.isLinked else { return }
            if phase == .active {
                OutboxRunner.shared.kick(ignoreBackoff: true)
                // The live connection died while iOS had the app frozen: renew it now, not when it times out.
                AppLifecycle.shared.foreground()
            }
            if phase == .background { OutboxRunner.shared.scheduleBackground() }
            // iOS lets the app start an activity only while it is in front, so that is when it tries.
            Task {
                if phase == .active { await LiveActivityController.shared.syncTokens() }
                await LiveActivityController.shared.refresh(startIfNeeded: phase == .active)
            }
            if phase == .active { Task { await SpotlightIndexer.refresh() } }
        }
    }
}

/// The Compose app, edge to edge. It draws its own sign-in, feed, composer and waiting list.
struct RootView: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.scenePhase) private var scenePhase

    /// Bumping this throws the Compose screen away and builds a new one, with a new GPU context. It
    /// works around a Compose for iOS bug (JetBrains CMP-5978) where every letter can draw blank. The
    /// main fix keeps the screen from drawing in the background at all (BackgroundDrawPause.kt); this
    /// is the safety net. The screen is rebuilt as the app comes to the front if it was built in the
    /// background (a launch for a push or a fetch), drew there a minute or more after the app left,
    /// or the app was away ten minutes. When, and what it costs: RenderRefreshPolicy.kt.
    @State private var composeGeneration = 0

    var body: some View {
        ComposeScreen(navigator: model.navigator)
            .id(composeGeneration)
            .ignoresSafeArea()
            .background(Color(uiColor: .obsidian).ignoresSafeArea())
            .onReceive(NotificationCenter.default.publisher(for: UIApplication.didEnterBackgroundNotification)) { _ in
                IosRenderRefreshKt.renderRefreshLeft(navigator: model.navigator)
            }
            // DidBecomeActive, not WillEnterForeground: Compose only starts a new screen's drawing if the
            // scene is no longer in the background when the screen joins the window.
            .onReceive(NotificationCenter.default.publisher(for: UIApplication.didBecomeActiveNotification)) { _ in
                // Always ask, so a long trip is used up even when the rebuild is skipped. A screen built or
                // drawn in the background is asked about again, each time the app comes from the background
                // (not after Control Centre or Face ID), until it is rebuilt. It can say yes the
                // first time the app is active, with no trip away, if the screen was built in the background.
                let rebuild = IosRenderRefreshKt.renderRefreshOnReturn()
                // A system screen (photo or file picker, share sheet) would outlive the rebuild and hand
                // its result to a screen that is gone. A voice note still recording (the app can record
                // in the background) would have no screen left to stop it. Keep the old screen then.
                if rebuild && !isPresentingSystemScreen() && !VoiceNotes.shared.isRecording {
                    IosRenderRefreshKt.renderRefreshRebuilding(navigator: model.navigator)
                    composeGeneration += 1
                }
            }
            // Which App Store storefront this is: the Team plan is offered only on the US one.
            .task { await StorefrontWatch.run() }
            // Buying Team in the app: StoreKit's purchases, renewals and refunds, on to the dashboard.
            .task { await AppStoreBridge.shared.run() }
            // The mic writes notes down on the phone; on iOS 26 that model downloads once, ahead of time.
            .task { if VoiceNotes.microphoneAllowed { await Transcriber.prepare() } }
            // The share sheet and Siri offer the projects last read here, so keep them fresh.
            .task(id: scenePhase) {
                guard scenePhase == .active else { return }
                while !Task.isCancelled {
                    if model.isLinked { await KnownProjects.refresh() }
                    try? await Task.sleep(for: .seconds(60))
                }
            }
    }
}

/// Whether any of the app's windows has a screen presented over it.
private func isPresentingSystemScreen() -> Bool {
    UIApplication.shared.connectedScenes
        .compactMap { $0 as? UIWindowScene }
        .flatMap { $0.windows }
        .contains { $0.rootViewController?.presentedViewController != nil }
}
