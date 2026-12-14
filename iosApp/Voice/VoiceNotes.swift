import ActivityKit
import AVFoundation
import Foundation
#if COMPOSE_APP
import ComposeApp
#else
import Shared
#endif

enum VoiceNoteError: LocalizedError {
    case microphoneOff, liveActivitiesOff, couldNotRecord, noProject, nothingHeard, refused

    var errorDescription: String? {
        switch self {
        case .microphoneOff: "Open Wildware Feed and allow the microphone once, then try again."
        case .liveActivitiesOff: "Turn on Live Activities for Wildware Feed in Settings to record without unlocking."
        case .couldNotRecord: "The microphone is busy. Try again in a moment."
        case .noProject: "There's no project to send it to yet."
        case .nothingHeard: "No words were picked up, so nothing was sent."
        case .refused: "The dashboard refused it. Open Wildware Feed to see why."
        }
    }
}

/// Records voice notes, writes down what was said, and posts the words to a project's feed.
/// The hold-to-talk button, the lock screen control, the Action button and Siri all share this one recorder.
@MainActor
final class VoiceNotes: ObservableObject {
    private typealias NoteState = VoiceNoteActivityAttributes.ContentState

    static let shared = VoiceNotes()

    @Published private(set) var startedAt: Date?
    @Published private(set) var level: Float = 0

    private var recorder: AVAudioRecorder?
    private var metering: Task<Void, Never>?

    var isRecording: Bool { recorder != nil }

    static var microphoneAllowed: Bool { AVAudioApplication.shared.recordPermission == .granted }

    func start() throws {
        guard recorder == nil else { return }
        do {
            try record()
        } catch {
            Self.releaseAudio()
            throw error
        }
    }

    /// Gives the phone's audio back, set as the app's own sounds want it: following the silent switch.
    private static func releaseAudio() {
        let session = AVAudioSession.sharedInstance()
        try? session.setActive(false, options: .notifyOthersOnDeactivation)
        try? session.setCategory(.ambient)
        #if COMPOSE_APP
        // A video or voice note still playing gets its loud sound back.
        _ = IosAudio.shared.settle()
        #endif
    }

    private func record() throws {
        let session = AVAudioSession.sharedInstance()
        try session.setCategory(.record, mode: .default)
        try session.setAllowHapticsAndSystemSoundsDuringRecording(true)
        try session.setActive(true)

        let file = URL.temporaryDirectory.appending(path: "voice-note-\(UUID().uuidString).m4a")
        let recorder = try AVAudioRecorder(url: file, settings: [
            AVFormatIDKey: Int(kAudioFormatMPEG4AAC),
            AVSampleRateKey: 44_100,
            AVNumberOfChannelsKey: 1,
            AVEncoderAudioQualityKey: AVAudioQuality.high.rawValue,
        ])
        recorder.isMeteringEnabled = true
        guard recorder.record() else {
            throw VoiceNoteError.couldNotRecord
        }
        self.recorder = recorder
        startedAt = .now
        metering = Task { [weak self] in
            while !Task.isCancelled, let recorder = self?.recorder {
                recorder.updateMeters()
                self?.level = Self.loudness(recorder.averagePower(forChannel: 0))
                try? await Task.sleep(for: .milliseconds(100))
            }
        }
    }

    func cancel() {
        guard let recording = stopRecording() else { return }
        try? FileManager.default.removeItem(at: recording.file)
        Task { await endActivity(nil) }
    }

    /// Stops recording and writes down what was said, then deletes the recording.
    /// Nil when the press was too short to be a note; throws `nothingHeard` when no words were picked up.
    func stop() async throws -> String? {
        try await stopWithWords()?.text
    }

    /// As `stop`, with the words the transcriber wasn't sure of, placed in the text, to offer others.
    func stopWithWords() async throws -> (text: String, words: [VoiceWord])? {
        guard let recording = stopRecording() else { return nil }
        defer { try? FileManager.default.removeItem(at: recording.file) }
        guard VoiceNote.shared.isLongEnough(seconds: recording.seconds) else { return nil }
        let heard = await Transcriber.transcribe(recording.file)
        guard let text = VoiceNote.shared.text(transcript: heard.phrases) else {
            throw VoiceNoteError.nothingHeard
        }
        return (text, VoiceWords.shared.place(text: text, best: heard.best, others: heard.others))
    }

    /// Posts what was said as a new message. A nil `project` means the last one used.
    /// It goes through the outbox, so with no signal it waits and sends later: `sent` says which happened.
    func post(_ text: String, to project: ProjectRef?) async throws -> (project: ProjectRef, sent: Bool) {
        guard Dashboard.isLinked else { throw DashboardError.notLinked }
        var destination = project ?? CredentialStore.lastProject
        if destination == nil, let client = Dashboard.client() {
            defer { client.close() }
            let projects = (try? await client.summary().projects) ?? []
            destination = VoiceNote.shared.destination(picked: nil, path: nil, lastUsed: nil, projects: projects)
        }
        guard let destination else { throw VoiceNoteError.noProject }
        CredentialStore.lastProject = destination
        let queued = OutboxQueue.enqueueMessage(label: "To \(destination.name)", thread: ["project": destination.slug], text: text, voice: true)
        let outcome = await OutboxQueue.flush(only: queued)
        if outcome == .refused { throw VoiceNoteError.refused }
        return (destination, outcome == .sent)
    }

    /// The lock screen's way to end a note: stop, write it down and post it to the last project used.
    func finish() async throws {
        guard isRecording else {
            // The app was restarted mid-note, so a Stop button is all that's left of it.
            await endActivity(nil)
            return
        }
        await updateActivity(NoteState(phase: .sending))
        do {
            guard let text = try await stop() else {
                await endActivity(nil)
                return
            }
            let posted = try await post(text, to: nil)
            await endActivity(NoteState(phase: posted.sent ? .sent : .queued, detail: posted.project.name))
        } catch {
            await endActivity(NoteState(phase: .failed, detail: error.localizedDescription))
            throw error
        }
    }

    /// What the lock screen control, the Action button and Siri do: start a note, or send the one recording.
    func toggleFromIntent() async throws {
        if isRecording {
            try await finish()
            return
        }
        guard Dashboard.isLinked else { throw DashboardError.notLinked }
        // Nothing can ask for permission from the lock screen, so the app must have asked already.
        guard Self.microphoneAllowed else { throw VoiceNoteError.microphoneOff }
        guard ActivityAuthorizationInfo().areActivitiesEnabled else { throw VoiceNoteError.liveActivitiesOff }

        // iOS stops a recording started this way unless a Live Activity shows it from the start.
        _ = try Activity.request(
            attributes: VoiceNoteActivityAttributes(startedAt: .now, projectName: CredentialStore.lastProject?.name),
            content: ActivityContent(state: NoteState(phase: .recording), staleDate: nil)
        )
        do {
            try start()
        } catch {
            await endActivity(NoteState(phase: .failed, detail: error.localizedDescription))
            throw error
        }
    }

    private func stopRecording() -> (file: URL, seconds: TimeInterval)? {
        guard let recorder else { return nil }
        let seconds = recorder.currentTime
        recorder.stop()
        self.recorder = nil
        metering?.cancel()
        startedAt = nil
        level = 0
        Self.releaseAudio()
        return (recorder.url, seconds)
    }

    private func updateActivity(_ state: NoteState) async {
        for activity in Activity<VoiceNoteActivityAttributes>.activities {
            await activity.update(ActivityContent(state: state, staleDate: nil))
        }
    }

    /// Ends the Live Activity. An outcome stays on the lock screen: a sent note for a moment, a failure until dismissed.
    private func endActivity(_ outcome: NoteState?) async {
        for activity in Activity<VoiceNoteActivityAttributes>.activities {
            guard let outcome else {
                // Its own last frame rather than none, so nothing half-drawn is left behind.
                await activity.end(activity.content, dismissalPolicy: .immediate)
                continue
            }
            let dismissal: ActivityUIDismissalPolicy = outcome.phase == .failed ? .default : .after(.now + 30)
            await activity.end(ActivityContent(state: outcome, staleDate: nil), dismissalPolicy: dismissal)
        }
    }

    /// The meter's decibels (-160 silent, 0 loudest) as 0...1, with ordinary speech near the middle.
    private static func loudness(_ decibels: Float) -> Float {
        min(max((decibels + 50) / 50, 0), 1)
    }
}
