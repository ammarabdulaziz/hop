import Foundation
import Network

private let netQueue = DispatchQueue(label: "hop.net", attributes: .concurrent)
let chunkSize = 512 * 1024
private let maxFrame = 8 * 1024 * 1024

/// Framed messages over mutually authenticated TLS 1.3.
/// Frame = u32 length + JSON. File body = (u32 length + bytes)*, ended by a zero length.
final class Wire: @unchecked Sendable {
    let conn: NWConnection
    init(_ c: NWConnection) { conn = c }

    static func parameters(_ id: Identity, expecting fingerprint: String?) -> NWParameters {
        let tls = NWProtocolTLS.Options()
        let sec = tls.securityProtocolOptions
        sec_protocol_options_set_min_tls_protocol_version(sec, .TLSv13)
        sec_protocol_options_set_local_identity(sec, sec_identity_create(id.secIdentity)!)
        sec_protocol_options_set_peer_authentication_required(sec, true)
        sec_protocol_options_set_tls_resumption_enabled(sec, false)
        // Outgoing: only the pinned phone may answer. Incoming: any certificate completes the
        // handshake, then Server checks the fingerprint before honouring a request.
        sec_protocol_options_set_verify_block(sec, { _, trust, done in
            guard let fingerprint else { return done(true) }
            let t = sec_trust_copy_ref(trust).takeRetainedValue()
            let leaf = (SecTrustCopyCertificateChain(t) as? [SecCertificate])?.first
            done(leaf.map { Identity.fingerprint(of: $0) == fingerprint } ?? false)
        }, netQueue)
        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true
        tcp.enableKeepalive = true
        tcp.keepaliveIdle = 10
        tcp.keepaliveInterval = 5
        tcp.keepaliveCount = 4
        tcp.connectionDropTime = 30
        return NWParameters(tls: tls, tcp: tcp)
    }

    var peerFingerprint: String? {
        guard let m = conn.metadata(definition: NWProtocolTLS.definition) as? NWProtocolTLS.Metadata else { return nil }
        var fp: String?
        _ = sec_protocol_metadata_access_peer_certificate_chain(m.securityProtocolMetadata) { cert in
            if fp == nil { fp = Identity.fingerprint(of: sec_certificate_copy_ref(cert).takeRetainedValue()) }
        }
        return fp
    }

    func start(timeout: TimeInterval = 6) async throws {
        let once = Once()
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (k: CheckedContinuation<Void, Error>) in
                conn.stateUpdateHandler = { s in
                    switch s {
                    case .ready: once.run { k.resume() }
                    case .failed(let e), .waiting(let e): once.run { self.conn.cancel(); k.resume(throwing: e) }
                    case .cancelled: once.run { k.resume(throwing: CancellationError()) }
                    default: break
                    }
                }
                conn.start(queue: netQueue)
                netQueue.asyncAfter(deadline: .now() + timeout) {
                    once.run { self.conn.cancel(); k.resume(throwing: HopError("Timed out")) }
                }
            }
        } onCancel: { conn.cancel() }
    }

    func close() { conn.cancel() }

    func send(_ d: Data) async throws {
        try await withCheckedThrowingContinuation { (k: CheckedContinuation<Void, Error>) in
            conn.send(content: d, completion: .contentProcessed { e in e.map { k.resume(throwing: $0) } ?? k.resume() })
        }
    }

    func receive(_ n: Int) async throws -> Data {
        try await withCheckedThrowingContinuation { (k: CheckedContinuation<Data, Error>) in
            conn.receive(minimumIncompleteLength: n, maximumLength: n) { d, _, _, e in
                if let d, d.count == n { k.resume(returning: d) }
                else { k.resume(throwing: e ?? Unreachable()) }
            }
        }
    }

    private func receiveLength(max: Int) async throws -> Int {
        let n = try await receive(4).reduce(0) { $0 << 8 | Int($1) }
        guard n <= max else { throw HopError("Malformed data") }
        return n
    }

    private func prefixed(_ d: Data) -> Data {
        withUnsafeBytes(of: UInt32(d.count).bigEndian) { Data($0) } + d
    }

    func sendJSON(_ o: [String: Any]) async throws {
        try await send(prefixed(JSONSerialization.data(withJSONObject: o)))
    }

    func receiveJSON() async throws -> [String: Any] {
        let n = try await receiveLength(max: maxFrame)
        guard n > 0, let o = try JSONSerialization.jsonObject(with: await receive(n)) as? [String: Any] else {
            throw HopError("Malformed message")
        }
        return o
    }

    /// Reads a reply and turns {"ok":false,"error":…} into a thrown error.
    @discardableResult func receiveOK() async throws -> [String: Any] {
        let r = try await receiveJSON()
        guard r["ok"] as? Bool == true else { throw HopError(r["error"] as? String ?? "The other device refused") }
        return r
    }

    func sendFile(_ url: URL, progress: (Int) -> Void) async throws {
        let h = try FileHandle(forReadingFrom: url)
        defer { try? h.close() }
        while let d = try h.read(upToCount: chunkSize), !d.isEmpty {
            try await send(prefixed(d))
            progress(d.count)
        }
        try await send(Data(count: 4))
    }

    func receiveFile(to h: FileHandle, progress: (Int) -> Void) async throws {
        while true {
            let n = try await receiveLength(max: maxFrame)
            if n == 0 { return }
            try h.write(contentsOf: await receive(n))
            progress(n)
        }
    }
}

final class Once: @unchecked Sendable {
    private let lock = NSLock()
    private var done = false
    func run(_ f: () -> Void) {
        lock.lock()
        let first = !done
        done = true
        lock.unlock()
        if first { f() }
    }
}
