import ComposeApp
import PhotosUI
import UIKit
import UniformTypeIdentifiers

/// The composer's paperclip, "Photos and videos": Apple's photo picker, which needs no photo library
/// permission. Each picture is sent as a JPEG, so HEIC photos open everywhere the dashboard shows
/// them, except a GIF or WebP, which goes as itself so it can still move; a video goes as the file it is.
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
                } else if let kept = Attachable.shared.keptPicture(typeIdentifiers: provider.registeredTypeIdentifiers),
                          let picture = await Self.file(from: provider, type: kept.typeIdentifier, name: "photo-\(index + 1).\(kept.fileExtension)") {
                    files.append(picture)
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

    /// The picture's own file, as [type], kept under [name] while the picker's copy still exists.
    /// Nil for one too big to send as itself, which then goes as a JPEG.
    private static func file(from provider: NSItemProvider, type: String, name: String) async -> PendingFile? {
        let most = Int(Attachable.shared.maxBytes(mimeType: Attachable.shared.typeOf(name: name)))
        return await withCheckedContinuation { continuation in
            _ = provider.loadFileRepresentation(forTypeIdentifier: type) { url, _ in
                let size = url.flatMap { try? $0.resourceValues(forKeys: [.fileSizeKey]).fileSize } ?? 0
                continuation.resume(returning: size > most ? nil : url.flatMap { KeptFile.pending($0, name: name) })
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

/// The composer's paperclip, "Take photo": the system camera, for one still picture. It needs the
/// camera permission, asked the first time. The photo goes as a JPEG, upright, at most 4096 px on its
/// long side and 10 MB. Cancelling attaches nothing.
final class CameraPicker: NSObject, FilePicker, UIImagePickerControllerDelegate, UINavigationControllerDelegate {
    // The same rules as CameraPhoto in Kotlin (composeApp Attachments.kt): keep the two in step.
    private static let maxLongSide: CGFloat = 4096
    private static let jpegQuality: CGFloat = 0.85
    private static let limitBytes = 10 * 1024 * 1024
    private var onPicked: (([PendingFile]) -> Void)?

    /// False where there is no camera (the simulator): the paperclip then leaves "Take photo" out.
    static var isAvailable: Bool { UIImagePickerController.isSourceTypeAvailable(.camera) }

    func pick(onPicked: @escaping ([PendingFile]) -> Void) {
        DispatchQueue.main.async {
            guard Self.isAvailable, let presenter = PickerPresenter.topController() else { return onPicked([]) }
            self.onPicked = onPicked
            let picker = UIImagePickerController()
            picker.sourceType = .camera
            picker.mediaTypes = [UTType.image.identifier]
            picker.delegate = self
            presenter.present(picker, animated: true)
        }
    }

    func imagePickerController(_ picker: UIImagePickerController, didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]) {
        picker.dismiss(animated: true)
        guard let onPicked else { return }
        self.onPicked = nil
        let image = info[.originalImage] as? UIImage
        Task.detached {
            let data = image.flatMap(Self.jpeg)
            await MainActor.run {
                onPicked(data.map { [IosPlatformKt.pendingFile(name: "photo.jpg", mimeType: "image/jpeg", data: $0)] } ?? [])
            }
        }
    }

    func imagePickerControllerDidCancel(_ picker: UIImagePickerController) {
        picker.dismiss(animated: true)
        onPicked?([])
        onPicked = nil
    }

    /// The picture as a JPEG. It is always drawn once more, which bakes the camera's sideways flag
    /// into the pixels (viewers that ignore it would show a portrait photo on its side) and leaves
    /// the metadata, location included, behind. The long side is capped, and over the byte limit
    /// it is drawn smaller until it fits.
    private static func jpeg(_ image: UIImage) -> Data? {
        var size = image.size
        let longSide = max(size.width, size.height)
        if longSide > maxLongSide {
            let scale = maxLongSide / longSide
            size = CGSize(width: (size.width * scale).rounded(), height: (size.height * scale).rounded())
        }
        while size.width >= 1, size.height >= 1 {
            let format = UIGraphicsImageRendererFormat()
            format.scale = 1
            let drawn = UIGraphicsImageRenderer(size: size, format: format).image { _ in
                image.draw(in: CGRect(origin: .zero, size: size))
            }
            guard let data = drawn.jpegData(compressionQuality: jpegQuality) else { return nil }
            if data.count <= limitBytes { return data }
            size = CGSize(width: (size.width * 0.7).rounded(), height: (size.height * 0.7).rounded())
        }
        return nil
    }
}
