import ComposeApp
import PhotosUI
import UIKit
import UniformTypeIdentifiers

/// The composer's paperclip, "Photos and videos": Apple's photo picker, which needs no photo library
/// permission. Each picture is sent as a JPEG, so HEIC photos open everywhere the dashboard shows
/// them; a video goes as the file it is.
final class PhotoPicker: NSObject, FilePicker, PHPickerViewControllerDelegate {
    private static let limit = 4
    private var onPicked: (([PendingFile]) -> Void)?

    func pick(onPicked: @escaping ([PendingFile]) -> Void) {
        DispatchQueue.main.async {
            guard let presenter = PickerPresenter.topController() else { return onPicked([]) }
            self.onPicked = onPicked
            var configuration = PHPickerConfiguration()
            configuration.filter = .any(of: [.images, .videos])
            configuration.selectionLimit = Self.limit
            let picker = PHPickerViewController(configuration: configuration)
            picker.delegate = self
            presenter.present(picker, animated: true)
        }
    }

    func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
        picker.dismiss(animated: true)
        guard let onPicked else { return }
        self.onPicked = nil
        Task {
            var files: [PendingFile] = []
            for (index, result) in results.enumerated() {
                let provider = result.itemProvider
                if provider.hasItemConformingToTypeIdentifier(UTType.movie.identifier) {
                    guard let video = await Self.video(from: provider) else { continue }
                    files.append(video)
                } else if let data = await Self.jpeg(from: provider) {
                    files.append(IosPlatformKt.pendingFile(name: "photo-\(index + 1).jpg", mimeType: "image/jpeg", data: data))
                }
            }
            await MainActor.run { onPicked(files) }
        }
    }

    private static func jpeg(from provider: NSItemProvider) async -> Data? {
        await withCheckedContinuation { continuation in
            provider.loadDataRepresentation(forTypeIdentifier: UTType.image.identifier) { data, _ in
                continuation.resume(returning: data.flatMap(UIImage.init(data:))?.jpegData(compressionQuality: 0.85))
            }
        }
    }

    /// The video's own file, kept while the picker's copy still exists (it goes when the handler returns).
    private static func video(from provider: NSItemProvider) async -> PendingFile? {
        await withCheckedContinuation { continuation in
            _ = provider.loadFileRepresentation(forTypeIdentifier: UTType.movie.identifier) { url, _ in
                continuation.resume(returning: url.flatMap {
                    KeptFile.pending($0, name: PickedFile.name(suggested: provider.suggestedName, file: $0))
                })
            }
        }
    }
}

/// A picked file copied to a folder this app keeps until it is sent, then read from there a piece at a
/// time (Kotlin's `pendingFileAt`), so a big video or document never has to fit in memory.
private enum KeptFile {
    static func pending(_ url: URL, name: String) -> PendingFile? {
        let folder = FileManager.default.temporaryDirectory.appending(path: "Picked", directoryHint: .isDirectory)
        try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let kept = folder.appending(path: UUID().uuidString)
        do {
            try FileManager.default.copyItem(at: url, to: kept)
        } catch {
            return nil
        }
        // Empty when the name says nothing better: Kotlin then goes by the name.
        let mimeType = UTType(filenameExtension: (name as NSString).pathExtension)?.preferredMIMEType
            ?? UTType(filenameExtension: url.pathExtension)?.preferredMIMEType
            ?? ""
        return IosPlatformKt.pendingFileAt(name: name, mimeType: mimeType, path: kept.path(percentEncoded: false))
    }
}

/// The composer's paperclip, "Files": the Files browser, for any file on the phone, in iCloud Drive or
/// another app's storage. Each pick is copied in, so no lasting access to the owner's files is kept.
final class DocumentPicker: NSObject, FilePicker, UIDocumentPickerDelegate {
    private var onPicked: (([PendingFile]) -> Void)?

    func pick(onPicked: @escaping ([PendingFile]) -> Void) {
        DispatchQueue.main.async {
            guard let presenter = PickerPresenter.topController() else { return onPicked([]) }
            self.onPicked = onPicked
            let picker = UIDocumentPickerViewController(forOpeningContentTypes: [.item], asCopy: true)
            picker.allowsMultipleSelection = true
            picker.delegate = self
            presenter.present(picker, animated: true)
        }
    }

    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        guard let onPicked else { return }
        self.onPicked = nil
        Task {
            var files: [PendingFile] = []
            for url in urls {
                defer { try? FileManager.default.removeItem(at: url) }
                guard let file = KeptFile.pending(url, name: url.lastPathComponent) else { continue }
                files.append(file)
            }
            await MainActor.run { onPicked(files) }
        }
    }

    func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
        onPicked?([])
        onPicked = nil
    }
}

private enum PickerPresenter {
    /// The screen on top, so the picker opens over whatever is showing.
    static func topController() -> UIViewController? {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        let window = scenes.flatMap(\.windows).first { $0.isKeyWindow } ?? scenes.first?.windows.first
        var top = window?.rootViewController
        while let presented = top?.presentedViewController { top = presented }
        return top
    }
}
