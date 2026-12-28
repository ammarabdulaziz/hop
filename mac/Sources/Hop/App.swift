import AppKit
import CoreImage.CIFilterBuiltins
import Network
import ServiceManagement
import SwiftUI
import UserNotifications

/// Something waiting to go to the phone. Saved to disk so it survives a restart.
struct Outgoing: Codable {
    let id: UUID
    let title: String
    var files: [URL] = []
    var text: String?
}

struct Transfer: Identifiable {
    enum State { case active, waiting, done, failed(String) }
    let id: UUID
    let title: String
    let incoming: Bool
    var fraction = 0.0
    var state = State.active
    var files: [URL] = []
}

@MainActor final class Model: ObservableObject {
    @Published var peer = Store.peer
    @Published var online: Bool?
    @Published var near = false
    @Published var transfers: [Transfer] = []
    @Published var pairing: URL?
    @Published var problem: String?
    @Published var dragOver = false
    @Published var atLogin = SMAppService.mainApp.status == .enabled
    private var server: Server?
    private var client: Client?
    private var totals: [UUID: Int64] = [:]
    private let monitor = NWPathMonitor()
    private var refresh: Task<Void, Never>?
    private var pairingNearby: Nearby?
    private var outbox: [Outgoing] = [] { didSet { try? JSONEncoder().encode(outbox).write(to: Self.outboxFile, options: .atomic) } }
    private var mayGoDirect: Set<UUID> = []
    private var pumping = false
    private static let outboxFile = Store.dir.appendingPathComponent("outbox.json")

    func start() {
        do {
            let id = try Identity.loadOrCreate(in: Store.dir)
            client = Client(identity: id)
            let downloads = FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask)[0]
            // Ask for Downloads access now rather than in the middle of the first transfer.
            Task.detached { _ = try? FileManager.default.contentsOfDirectory(atPath: downloads.path) }
            let s = Server(identity: id, folder: downloads) { e in Task { @MainActor in self.handle(e) } }
            try s.start { p in Task { @MainActor in self.problem = p } }
            server = s
        } catch { problem = error.localizedDescription }
        outbox = (try? JSONDecoder().decode([Outgoing].self, from: Data(contentsOf: Self.outboxFile))) ?? []
        for o in outbox { add(Transfer(id: o.id, title: o.title, incoming: false, state: .waiting, files: o.files)) }
        if let peer { listenNearby(peer.secret) } else { startPairing() }
        // Tell the phone our new address whenever the network changes.
        monitor.pathUpdateHandler = { _ in Task { @MainActor in self.check() } }
        monitor.start(queue: .global())
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound]) { _, _ in }
    }

    func startPairing() {
        guard let p = server?.newPairing() else { return }
        pairing = p.url
        pairingNearby?.stop()
        // Lets a new phone pair over Bluetooth and Wi-Fi Direct when there's no shared network.
        pairingNearby = Nearby(secret: p.secret) { _ in }
    }

    func cancelPairing() {
        pairing = nil
        pairingNearby?.stop()
        pairingNearby = nil
    }

    private func listenNearby(_ secret: String) {
        client?.nearby?.stop()
        client?.nearby = Nearby(secret: secret) { n in Task { @MainActor in self.near = n; if n { self.check() } } }
    }

    func check() {
        guard peer != nil, let client else { return }
        refresh?.cancel()
        refresh = Task {
            try? await Task.sleep(for: .seconds(1))
            if Task.isCancelled { return }
            let ok = (try? await client.hello()) != nil
            if Task.isCancelled { return }
            online = ok
            peer = Store.peer
            if ok { pump() }
        }
    }

    func send(files: [URL]) {
        guard !files.isEmpty else { return }
        enqueue(Outgoing(id: UUID(), title: files.count == 1 ? files[0].lastPathComponent : "\(files.count) files", files: files))
    }

    func sendClipboard() {
        let pb = NSPasteboard.general
        if let urls = pb.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL], !urls.isEmpty {
            return send(files: urls)
        }
        guard let text = pb.string(forType: .string), !text.isEmpty else { return notify("Nothing to send", "Your clipboard is empty.") }
        send(text: text)
    }

    func send(text: String) { enqueue(Outgoing(id: UUID(), title: "“\(text.prefix(40))”", text: text)) }

    private func enqueue(_ o: Outgoing) {
        add(Transfer(id: o.id, title: o.title, incoming: false, state: .waiting, files: o.files))
        outbox.append(o)
        sendNow(o.id)
    }

    /// The person asked for this one, so it may use the direct route. Automatic retries may not:
    /// they would drop this Mac's Wi-Fi without warning.
    func sendNow(_ id: UUID) { mayGoDirect.insert(id); pump() }

    func remove(_ id: UUID) {
        outbox.removeAll { $0.id == id }
        transfers.removeAll { $0.id == id }
    }

    private func pump() {
        guard !pumping, let client, peer != nil else { return }
        pumping = true
        Task {
            defer { pumping = false }
            // Things the person just sent go first; they may open the direct route for the rest.
            while let o = outbox.first(where: { mayGoDirect.contains($0.id) }) ?? outbox.first {
                let direct = mayGoDirect.remove(o.id) != nil
                update(o.id) { $0.state = .active; $0.fraction = 0 }
                do {
                    try await deliver(o, client, direct)
                    outbox.removeAll { $0.id == o.id }
                    update(o.id) { $0.state = .done }
                    online = true
                } catch let e where e is HopError || e is CocoaError { // refused, or the file can't be read
                    outbox.removeAll { $0.id == o.id }
                    update(o.id) { $0.state = .failed(e.localizedDescription) }
                    notify("Couldn't send \(o.title)", e.localizedDescription)
                } catch {
                    update(o.id) { $0.state = .waiting }
                    online = false
                    if direct { notify("Queued: \(o.title)", "\(error.localizedDescription). It will send when your phone is reachable.") }
                    if !outbox.contains(where: { mayGoDirect.contains($0.id) }) { return }
                }
            }
        }
    }

    private nonisolated func deliver(_ o: Outgoing, _ client: Client, _ direct: Bool) async throws {
        if let t = o.text { return try await client.send(text: t, direct: direct) }
        var last = Date.distantPast
        try await client.send(files: o.files, direct: direct) { done, total in
            guard Date().timeIntervalSince(last) > 0.1 else { return }
            last = Date()
            Task { @MainActor in self.update(o.id) { $0.fraction = Double(done) / Double(max(total, 1)) } }
        }
    }

    private func add(_ t: Transfer) { transfers = Array(([t] + transfers).prefix(12)) }
    private func update(_ id: UUID, _ f: (inout Transfer) -> Void) {
        if let i = transfers.firstIndex(where: { $0.id == id }) { f(&transfers[i]) }
    }

    private func handle(_ e: Event) {
        switch e {
        case .paired(let p):
            peer = p; online = true
            cancelPairing()
            listenNearby(p.secret)
            notify("Paired with \(p.name)", "Drop files on the menu bar icon to send them.")
        case .seen: online = true; peer = Store.peer; pump()
        case .text(let t):
            NSPasteboard.general.clearContents()
            NSPasteboard.general.setString(t, forType: .string)
            add(Transfer(id: UUID(), title: "“\(t.prefix(40))”", incoming: true, state: .done))
            let link = URL(string: t.trimmingCharacters(in: .whitespacesAndNewlines)).flatMap { ["http", "https"].contains($0.scheme) ? $0 : nil }
            notify(link == nil ? "Copied from your phone" : "Link from your phone — click to open", String(t.prefix(120)), open: link)
        case .started(let id, let title, let total):
            totals[id] = total
            add(Transfer(id: id, title: title, incoming: true))
        case .progress(let id, let done):
            update(id) { $0.fraction = Double(done) / Double(max(totals[id] ?? 1, 1)) }
        case .finished(let id, let files):
            totals[id] = nil
            update(id) { $0.state = .done; $0.files = files }
            notify("Received \(files.count == 1 ? files[0].lastPathComponent : "\(files.count) files")", "Saved to Downloads", open: files.first)
        case .failed(let id, let error):
            totals[id] = nil
            update(id) { $0.state = .failed(error) }
            notify("Transfer failed", error)
        }
    }

    private func notify(_ title: String, _ body: String, open: URL? = nil) {
        let c = UNMutableNotificationContent()
        c.title = title
        c.body = body
        if let open { c.userInfo = ["open": open.absoluteString] }
        UNUserNotificationCenter.current().add(.init(identifier: UUID().uuidString, content: c, trigger: nil))
    }
}

@MainActor final class AppDelegate: NSObject, NSApplicationDelegate, UNUserNotificationCenterDelegate {
    private let model = Model()
    private let popover = NSPopover()
    private var item: NSStatusItem!

    func applicationDidFinishLaunching(_ n: Notification) {
        UNUserNotificationCenter.current().delegate = self
        item = NSStatusBar.system.statusItem(withLength: NSStatusItem.squareLength)
        let button = item.button!
        button.image = menuBarIcon()
        let target = DropTarget(frame: button.bounds)
        target.autoresizingMask = [.width, .height]
        target.onClick = { [weak self] in self?.toggle() }
        target.onDrop = { [weak self] urls in self?.model.send(files: urls); self?.show() }
        button.addSubview(target)
        popover.behavior = .transient
        popover.contentViewController = NSHostingController(rootView: Panel(model: model))
        NSApp.servicesProvider = self
        NSUpdateDynamicServices()
        model.start()
        _ = takeShared()
        if model.peer == nil { DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { self.show() } }
    }

    /// Collects what the Share menu extension left for us.
    private func takeShared() -> Bool {
        let pb = NSPasteboard(name: .init("com.ammarabdulaziz.hop.share"))
        let urls = pb.readObjects(forClasses: [NSURL.self]) as? [URL] ?? []
        pb.clearContents()
        send(urls)
        return !urls.isEmpty
    }

    /// Sent when Hop is opened while already running: by the extension, or by the person.
    func applicationShouldHandleReopen(_ app: NSApplication, hasVisibleWindows: Bool) -> Bool {
        if !takeShared() { show() }
        return false
    }

    func application(_ app: NSApplication, open urls: [URL]) { send(urls) }

    private func send(_ urls: [URL]) {
        model.send(files: urls.filter(\.isFileURL))
        urls.filter { ["http", "https"].contains($0.scheme) }.forEach { model.send(text: $0.absoluteString) }
    }

    private func toggle() { popover.isShown ? popover.performClose(nil) : show() }

    private func show() {
        guard let b = item.button, !popover.isShown else { return }
        if model.peer == nil && model.pairing == nil { model.startPairing() }
        model.check()
        NSApp.activate(ignoringOtherApps: true)
        popover.show(relativeTo: b.bounds, of: b, preferredEdge: .minY)
        popover.contentViewController?.view.window?.makeKey()
    }

    /// Finder > right-click > Services > Send to Phone with Hop
    @objc func sendToPhone(_ pb: NSPasteboard, userData: String, error: AutoreleasingUnsafeMutablePointer<NSString>) {
        model.send(files: pb.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL] ?? [])
    }

    nonisolated func userNotificationCenter(_ c: UNUserNotificationCenter, willPresent n: UNNotification) async -> UNNotificationPresentationOptions { [.banner, .sound] }

    nonisolated func userNotificationCenter(_ c: UNUserNotificationCenter, didReceive r: UNNotificationResponse) async {
        guard let s = r.notification.request.content.userInfo["open"] as? String, let u = URL(string: s) else { return }
        await MainActor.run {
            if u.isFileURL { NSWorkspace.shared.activateFileViewerSelecting([u]) } else { NSWorkspace.shared.open(u) }
        }
    }
}

/// The mark from assets/icon.svg in one colour, with the shared part cut out.
/// As a template, macOS tints it to suit the menu bar.
private func menuBarIcon() -> NSImage {
    let image = NSImage(size: NSSize(width: 19, height: 18), flipped: true) { _ in
        let t = NSAffineTransform()
        t.translateX(by: -2.565, yBy: -3.73)
        t.scale(by: 0.38)
        t.concat()
        let screens = NSBezierPath(roundedRect: NSRect(x: 9.5, y: 14, width: 37, height: 26), xRadius: 6, yRadius: 6)
        screens.append(NSBezierPath(roundedRect: NSRect(x: 33, y: 20, width: 21, height: 33), xRadius: 6, yRadius: 6))
        screens.windingRule = .evenOdd
        screens.fill()
        return true
    }
    image.isTemplate = true
    image.accessibilityDescription = "Hop"
    return image
}

/// Sits over the menu bar button so files can be dropped straight on the icon.
final class DropTarget: NSView {
    var onClick: () -> Void = {}
    var onDrop: ([URL]) -> Void = { _ in }
    override init(frame: NSRect) { super.init(frame: frame); registerForDraggedTypes([.fileURL]) }
    required init?(coder: NSCoder) { fatalError() }
    override func mouseDown(with e: NSEvent) { onClick() }
    override func draggingEntered(_ s: NSDraggingInfo) -> NSDragOperation { .copy }
    override func performDragOperation(_ s: NSDraggingInfo) -> Bool {
        let urls = s.draggingPasteboard.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL] ?? []
        onDrop(urls)
        return !urls.isEmpty
    }
}

struct Panel: View {
    @ObservedObject var model: Model

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            if let p = model.problem { Text(p).font(.callout).foregroundStyle(.red).fixedSize(horizontal: false, vertical: true) }
            if let url = model.pairing { pair(url) } else if let peer = model.peer { main(peer) }
            Divider()
            HStack {
                Toggle("Open at login", isOn: $model.atLogin).toggleStyle(.checkbox).onChange(of: model.atLogin) { _, on in
                    do { on ? try SMAppService.mainApp.register() : try SMAppService.mainApp.unregister() }
                    catch { model.atLogin = SMAppService.mainApp.status == .enabled }
                }
                Spacer()
                if model.peer != nil {
                    Button(model.pairing == nil ? "Pair again" : "Cancel") {
                        if model.pairing == nil { model.startPairing() } else { model.cancelPairing() }
                    }
                }
                Button("Quit") { NSApp.terminate(nil) }
            }.font(.callout)
        }
        .padding(16)
        .frame(width: 320)
    }

    private func pair(_ url: URL) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("Pair your phone").font(.headline)
            Text("Open Hop on your phone, tap Scan code, and point it here.").font(.callout).foregroundStyle(.secondary)
            Image(nsImage: qr(url.absoluteString)).interpolation(.none).resizable().scaledToFit()
                .padding(10).background(.white, in: RoundedRectangle(cornerRadius: 10))
                .accessibilityLabel("Pairing QR code")
            HStack {
                Text("Works once, for five minutes.").font(.caption).foregroundStyle(.secondary)
                Spacer()
                Button("New code") { model.startPairing() }.font(.caption)
            }
        }
    }

    private func main(_ peer: Peer) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 6) {
                Text(peer.name).font(.headline)
                Spacer()
                Circle().fill(model.online == true || model.near ? .green : .secondary).frame(width: 7, height: 7)
                Text(model.online == true ? "Connected" : model.near ? "Nearby" : model.online == nil ? "Checking…" : "Not reachable").font(.caption).foregroundStyle(.secondary)
            }
            Text("Drop files here")
                .foregroundStyle(.secondary)
                .frame(maxWidth: .infinity, minHeight: 84)
                .background(model.dragOver ? Color.accentColor.opacity(0.15) : Color.primary.opacity(0.04), in: RoundedRectangle(cornerRadius: 10))
                .overlay(RoundedRectangle(cornerRadius: 10).strokeBorder(model.dragOver ? Color.accentColor : .secondary.opacity(0.4), style: .init(lineWidth: 1, dash: [5])))
                .dropDestination(for: URL.self) { urls, _ in model.send(files: urls.filter(\.isFileURL)); return true } isTargeted: { model.dragOver = $0 }
            HStack {
                Button("Choose files…", action: choose)
                Button("Send clipboard") { model.sendClipboard() }
            }
            ForEach(model.transfers.prefix(6)) { row($0) }
        }
    }

    private func row(_ t: Transfer) -> some View {
        HStack(spacing: 8) {
            Image(systemName: t.incoming ? "arrow.down" : "arrow.up").foregroundStyle(.secondary).frame(width: 14)
            VStack(alignment: .leading, spacing: 3) {
                Text(t.title).lineLimit(1).truncationMode(.middle)
                switch t.state {
                case .active: ProgressView(value: min(max(t.fraction, 0), 1))
                case .failed(let e): Text(e).font(.caption).foregroundStyle(.red).fixedSize(horizontal: false, vertical: true)
                case .waiting: Text("Waiting for your phone").font(.caption).foregroundStyle(.secondary)
                case .done: EmptyView()
                }
            }
            Spacer(minLength: 0)
            if case .waiting = t.state {
                Button("Send now") { model.sendNow(t.id) }.buttonStyle(.link)
                Button { model.remove(t.id) } label: { Image(systemName: "xmark") }.buttonStyle(.plain).accessibilityLabel("Remove from queue")
            } else if t.incoming, let f = t.files.first {
                Button("Show") { NSWorkspace.shared.activateFileViewerSelecting(t.files.isEmpty ? [f] : t.files) }.buttonStyle(.link)
            }
        }.font(.callout)
    }

    private func choose() {
        let p = NSOpenPanel()
        p.allowsMultipleSelection = true
        p.canChooseDirectories = true
        NSApp.activate(ignoringOtherApps: true)
        if p.runModal() == .OK { model.send(files: p.urls) }
    }

    private func qr(_ s: String) -> NSImage {
        let f = CIFilter.qrCodeGenerator()
        f.message = Data(s.utf8)
        guard let o = f.outputImage, let cg = CIContext().createCGImage(o, from: o.extent) else { return NSImage() }
        return NSImage(cgImage: cg, size: o.extent.size)
    }
}
