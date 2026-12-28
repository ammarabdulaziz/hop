import Foundation
import Network

enum Event {
    case paired(Peer)
    case seen
    case text(String)
    case started(id: UUID, title: String, total: Int64)
    case progress(id: UUID, done: Int64)
    case finished(id: UUID, files: [URL])
    case failed(id: UUID, error: String)
}

/// Phone → Mac.
final class Server: @unchecked Sendable {
    private let identity: Identity
    private let folder: URL
    private let onEvent: (Event) -> Void
    private var listener: NWListener?
    private let lock = NSLock()
    private var token: (value: String, expires: Date)?

    init(identity: Identity, folder: URL, onEvent: @escaping (Event) -> Void) {
        self.identity = identity
        self.folder = folder
        self.onEvent = onEvent
    }

    func start(onState: @escaping (String?) -> Void) throws {
        let params = Wire.parameters(identity, expecting: nil)
        params.allowLocalEndpointReuse = true
        let l = try NWListener(using: params, on: .init(rawValue: macPort)!)
        l.service = .init(name: "Hop \(identity.fingerprint.prefix(8))", type: "_hopmac._tcp")
        l.newConnectionHandler = { [weak self] c in
            guard let self else { return c.cancel() }
            if forceDirect, case .hostPort(let h, _) = c.endpoint, !"\(h)".hasPrefix(directSubnet) { return c.cancel() }
            Task { await self.handle(Wire(c)) }
        }
        l.stateUpdateHandler = { s in
            switch s {
            case .ready: onState(nil)
            case .failed(let e): onState("Can't listen for your phone: \(e.localizedDescription)")
            default: break
            }
        }
        l.start(queue: .global())
        listener = l
    }

    /// The QR code: a one-time secret, valid for five minutes, that becomes the devices' shared secret.
    func newPairing() -> (url: URL, secret: String) {
        let t = (0..<32).map { _ in String(format: "%02x", UInt8.random(in: 0...255)) }.joined()
        lock.withLock { token = (t, Date().addingTimeInterval(300)) }
        var c = URLComponents()
        c.scheme = "hop"
        c.host = "pair"
        c.queryItems = [.init(name: "n", value: macName()), .init(name: "f", value: identity.fingerprint),
                        .init(name: "t", value: t), .init(name: "p", value: "\(macPort)"),
                        .init(name: "h", value: localHosts().joined(separator: ","))]
        return (c.url!, t)
    }

    /// A guess burns the token, so it can't be brute-forced.
    private func redeem(_ t: String?) -> Bool {
        lock.withLock {
            defer { token = nil }
            guard let token, let t else { return false }
            return token.value == t && token.expires > Date()
        }
    }

    private func handle(_ w: Wire) async {
        defer { w.close() }
        do {
            try await w.start()
            guard let fp = w.peerFingerprint else { return }
            let m = try await w.receiveJSON()
            let type = m["type"] as? String
            if type == "pair" {
                guard let secret = m["token"] as? String, redeem(secret) else {
                    return try await refuse(w, "That code has expired. Scan the new one on your Mac.")
                }
                let p = Peer(name: m["name"] as? String ?? "Phone", fingerprint: fp,
                             hosts: m["hosts"] as? [String] ?? [], port: phonePort, secret: secret)
                Store.peer = p
                try await w.sendJSON(["ok": true, "name": macName(), "hosts": localHosts()])
                await drain(w)
                return onEvent(.paired(p))
            }
            guard var peer = Store.peer, peer.fingerprint == fp else {
                return try await refuse(w, "This phone isn't paired with this Mac")
            }
            onEvent(.seen)
            switch type {
            case "hello":
                if let h = m["hosts"] as? [String], !h.isEmpty, h != peer.hosts { peer.hosts = h; Store.peer = peer }
                try await w.sendJSON(["ok": true, "name": macName(), "hosts": localHosts()])
            case "text":
                onEvent(.text(m["text"] as? String ?? ""))
                try await w.sendJSON(["ok": true])
            case "send":
                try await receive(m["items"] as? [[String: Any]] ?? [], w)
            default:
                try await refuse(w, "Update Hop on your Mac")
            }
            await drain(w)
        } catch { /* the transfer path reports its own failures */ }
    }

    private func refuse(_ w: Wire, _ why: String) async throws {
        try await w.sendJSON(["ok": false, "error": why])
        await drain(w)
    }

    /// Wait for the phone to hang up so closing doesn't cut off our last reply.
    private func drain(_ w: Wire) async {
        let t = Task { try? await Task.sleep(for: .seconds(3)); w.close() }
        _ = try? await w.receive(1)
        t.cancel()
    }

    private func receive(_ items: [[String: Any]], _ w: Wire) async throws {
        let id = UUID()
        let names = items.map { safeName($0["name"] as? String ?? "") }
        guard let first = names.first else { return try await refuse(w, "Nothing to receive") }
        let total = items.reduce(Int64(0)) { $0 + max(0, ($1["size"] as? NSNumber)?.int64Value ?? 0) }
        onEvent(.started(id: id, title: names.count == 1 ? first : "\(names.count) files", total: total))
        var saved: [URL] = []
        var partial: URL?
        do {
            let free = try folder.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]).volumeAvailableCapacityForImportantUsage ?? .max
            guard total < free else { throw HopError("Not enough space on your Mac") }
            try await w.sendJSON(["ok": true])
            var done: Int64 = 0
            for name in names {
                let part = folder.appendingPathComponent(".\(UUID().uuidString).hoppart")
                guard FileManager.default.createFile(atPath: part.path, contents: nil) else {
                    throw HopError("Hop can't write to \(folder.lastPathComponent). Allow it in System Settings > Privacy & Security > Files and Folders.")
                }
                partial = part
                let h = try FileHandle(forWritingTo: part)
                defer { try? h.close() }
                try await w.receiveFile(to: h) { done += Int64($0); onEvent(.progress(id: id, done: done)) }
                let dest = try moveUnique(part, name)
                partial = nil
                saved.append(dest)
            }
            try await w.sendJSON(["ok": true])
            onEvent(.finished(id: id, files: saved))
        } catch {
            if let partial { try? FileManager.default.removeItem(at: partial) }
            try? await w.sendJSON(["ok": false, "error": error.localizedDescription])
            onEvent(.failed(id: id, error: error.localizedDescription))
            throw error
        }
    }

    private func safeName(_ n: String) -> String {
        let bad = CharacterSet(charactersIn: "/:\\").union(.controlCharacters)
        var s = n.components(separatedBy: bad).joined(separator: "_").trimmingCharacters(in: .whitespaces)
        while s.hasPrefix(".") { s.removeFirst() }
        if s.utf8.count > 200 {
            let ext = (s as NSString).pathExtension
            s = String((s as NSString).deletingPathExtension.prefix(50)) + (ext.isEmpty || ext.count > 10 ? "" : ".\(ext)")
        }
        return s.isEmpty ? "File from phone" : s
    }

    private func moveUnique(_ from: URL, _ name: String) throws -> URL {
        let ns = name as NSString
        for i in 1...9999 {
            let n = i == 1 ? name : "\(ns.deletingPathExtension) \(i)" + (ns.pathExtension.isEmpty ? "" : ".\(ns.pathExtension)")
            let to = folder.appendingPathComponent(n)
            if FileManager.default.fileExists(atPath: to.path) { continue }
            try FileManager.default.moveItem(at: from, to: to)
            return to
        }
        throw HopError("Too many files named \(name)")
    }
}
