import AppKit
import UniformTypeIdentifiers

/// "Send to Phone" in the macOS Share menu. Passes the items to the Hop app, which does the sending.
@objc(ShareController)
final class ShareController: NSViewController {
    override func loadView() { view = NSView(frame: NSRect(x: 0, y: 0, width: 1, height: 1)) }

    override func viewDidAppear() {
        super.viewDidAppear()
        Task { @MainActor in
            do {
                let urls = await items()
                guard !urls.isEmpty else { throw CocoaError(.fileReadUnsupportedScheme) }
                // Hop.app/Contents/PlugIns/HopShare.appex → Hop.app
                let app = Bundle.main.bundleURL.deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
                // A sandboxed extension may only open documents in an app that claims their type.
                // Hop doesn't want to be in every Open With menu, so leave the items on a private
                // pasteboard and wake the app, which collects them (see AppDelegate.takeShared).
                let pb = NSPasteboard(name: .init("com.ammarabdulaziz.hop.share"))
                pb.clearContents()
                pb.writeObjects(urls as [NSURL])
                let how = NSWorkspace.OpenConfiguration()
                how.activates = false
                _ = try await NSWorkspace.shared.openApplication(at: app, configuration: how)
                extensionContext?.completeRequest(returningItems: nil)
            } catch {
                NSLog("Hop share failed: \(error)")
                extensionContext?.cancelRequest(withError: error)
            }
        }
    }

    private func items() async -> [URL] {
        var out: [URL] = []
        let providers = (extensionContext?.inputItems as? [NSExtensionItem] ?? []).flatMap { $0.attachments ?? [] }
        for p in providers {
            let type = [UTType.fileURL, .url].first { p.hasItemConformingToTypeIdentifier($0.identifier) }
            guard let type else { continue }
            let url: URL? = await withCheckedContinuation { k in
                p.loadItem(forTypeIdentifier: type.identifier, options: nil) { v, _ in
                    k.resume(returning: v as? URL ?? (v as? Data).flatMap { URL(dataRepresentation: $0, relativeTo: nil) })
                }
            }
            if let url { out.append(url) }
        }
        return out
    }
}
