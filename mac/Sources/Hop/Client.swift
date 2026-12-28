import Foundation
import Network

/// Mac → phone.
final class Client: @unchecked Sendable {
    let identity: Identity
    var nearby: Nearby?
    init(identity: Identity) { self.identity = identity }

    /// direct: also allow the Wi-Fi Direct route, which takes this Mac off its network for a moment.
    private func session(direct: Bool, _ body: (Wire) async throws -> Void) async throws {
        guard let peer = Store.peer else { throw HopError("Pair your phone first") }
        let canGoDirect = direct && nearby?.isNear == true
        if let w = await reach(peer, search: !canGoDirect) {
            defer { w.close() }
            return try await body(w)
        }
        guard canGoDirect, let nearby else { throw Unreachable(name: peer.name) }
        let ip: String
        do { ip = try await nearby.openLink() } catch { throw Unreachable(name: peer.name, detail: error.localizedDescription) }
        defer { nearby.closeLink() }
        guard let w = await race([.hostPort(host: .init(ip), port: .init(rawValue: peer.port)!)], peer) else { throw Unreachable(name: peer.name) }
        defer { w.close() }
        try await body(w)
    }

    func hello() async throws {
        try await session(direct: false) { w in
            try await w.sendJSON(["type": "hello", "name": macName(), "hosts": localHosts()])
            remember(try await w.receiveOK())
        }
    }

    func send(text: String, direct: Bool) async throws {
        try await session(direct: direct) { w in
            try await w.sendJSON(["type": "text", "text": text])
            try await w.receiveOK()
        }
    }

    /// progress(bytes sent so far, total bytes)
    func send(files: [URL], direct: Bool, progress: @escaping (Int64, Int64) -> Void) async throws {
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("hop-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: tmp) }
        var ready: [(url: URL, name: String, size: Int64)] = []
        for f in files {
            var url = f
            var isDir: ObjCBool = false
            guard FileManager.default.fileExists(atPath: f.path, isDirectory: &isDir) else { throw HopError("\(f.lastPathComponent) no longer exists") }
            if isDir.boolValue { // folders and bundles travel as a zip
                try FileManager.default.createDirectory(at: tmp, withIntermediateDirectories: true)
                url = tmp.appendingPathComponent("\(ready.count)-\(f.lastPathComponent).zip")
                try run("/usr/bin/ditto", ["-c", "-k", "--keepParent", f.path, url.path])
            }
            let size = (try FileManager.default.attributesOfItem(atPath: url.path)[.size] as? NSNumber)?.int64Value ?? 0
            ready.append((url, isDir.boolValue ? f.lastPathComponent + ".zip" : f.lastPathComponent, size))
        }
        let total = ready.reduce(0) { $0 + $1.size }
        try await session(direct: direct) { w in
            try await w.sendJSON(["type": "send", "items": ready.map { ["name": $0.name, "size": $0.size] as [String: Any] }])
            try await w.receiveOK()
            var sent: Int64 = 0
            for f in ready { try await w.sendFile(f.url) { sent += Int64($0); progress(sent, total) } }
            try await w.receiveOK() // the phone has saved everything
        }
    }

    private func remember(_ r: [String: Any]) {
        guard var p = Store.peer, let hosts = r["hosts"] as? [String], !hosts.isEmpty else { return }
        p.hosts = hosts
        if let n = r["name"] as? String { p.name = n }
        if p != Store.peer { Store.peer = p }
    }

    /// Tries every known address at once, then looks the phone up with Bonjour.
    private func reach(_ peer: Peer, search: Bool) async -> Wire? {
        if forceDirect { return nil }
        let known = peer.hosts.map { NWEndpoint.hostPort(host: .init($0), port: .init(rawValue: peer.port)!) }
        // Don't wait long on the shared network when the phone is right here.
        if let w = await race(known, peer, timeout: search ? 4 : 2.5) { return w }
        return search ? await race(await browse(), peer) : nil
    }

    private func race(_ endpoints: [NWEndpoint], _ peer: Peer, timeout: TimeInterval = 4) async -> Wire? {
        await withTaskGroup(of: Wire?.self) { g in
            for e in endpoints {
                g.addTask {
                    // Let the direct LAN route win over the Tailscale tunnel when both work.
                    if case .hostPort(let h, _) = e, isTailscale("\(h)") {
                        do { try await Task.sleep(for: .milliseconds(1200)) } catch { return nil }
                    }
                    let w = Wire(NWConnection(to: e, using: Wire.parameters(self.identity, expecting: peer.fingerprint)))
                    do { try await w.start(timeout: timeout) } catch { return nil }
                    if Task.isCancelled { w.close(); return nil }
                    return w
                }
            }
            var winner: Wire?
            for await w in g {
                guard let w else { continue }
                if winner == nil { winner = w; g.cancelAll() } else { w.close() }
            }
            return winner
        }
    }

    private func browse() async -> [NWEndpoint] {
        let b = NWBrowser(for: .bonjour(type: "_hopphone._tcp", domain: nil), using: .tcp)
        b.start(queue: .global())
        defer { b.cancel() }
        for _ in 0..<12 {
            try? await Task.sleep(for: .milliseconds(250))
            if !b.browseResults.isEmpty { return b.browseResults.map(\.endpoint) }
        }
        return []
    }
}
