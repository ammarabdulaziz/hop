import CryptoKit
import Foundation
import Security

struct HopError: LocalizedError {
    let message: String
    init(_ m: String) { message = m }
    var errorDescription: String? { message }
}

/// The phone can't be reached right now. The item stays queued instead of failing.
struct Unreachable: LocalizedError {
    var name = "Your phone"
    var detail: String?
    var errorDescription: String? { detail ?? "\(name) isn't reachable right now" }
}

/// This Mac's long-lived TLS identity. The phone pins its fingerprint while pairing.
struct Identity {
    let secIdentity: SecIdentity
    let fingerprint: String

    static func loadOrCreate(in dir: URL) throws -> Identity {
        let p12 = dir.appendingPathComponent("identity.p12")
        if !FileManager.default.fileExists(atPath: p12.path) { try create(p12) }
        var out: CFArray?
        let opts: [CFString: Any] = [kSecImportExportPassphrase: "hop", kSecImportToMemoryOnly: true]
        let status = SecPKCS12Import(try Data(contentsOf: p12) as CFData, opts as CFDictionary, &out)
        guard status == errSecSuccess,
              let item = (out as? [[String: Any]])?.first,
              let ref = item[kSecImportItemIdentity as String] else {
            throw HopError("Could not load this Mac's identity (\(status))")
        }
        let identity = ref as! SecIdentity
        var cert: SecCertificate?
        SecIdentityCopyCertificate(identity, &cert)
        guard let cert else { throw HopError("Identity has no certificate") }
        return Identity(secIdentity: identity, fingerprint: fingerprint(of: cert))
    }

    static func fingerprint(of cert: SecCertificate) -> String {
        SHA256.hash(data: SecCertificateCopyData(cert) as Data).map { String(format: "%02x", $0) }.joined()
    }

    private static func create(_ p12: URL) throws {
        let fm = FileManager.default
        // Key material only ever sits in a private (0700) directory.
        let tmp = p12.deletingLastPathComponent().appendingPathComponent("tmp-\(UUID().uuidString)")
        try fm.createDirectory(at: tmp, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        defer { try? fm.removeItem(at: tmp) }
        let key = tmp.appendingPathComponent("k").path, crt = tmp.appendingPathComponent("c").path
        let out = tmp.appendingPathComponent("p").path
        try run("/usr/bin/openssl", ["ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", key])
        try run("/usr/bin/openssl", ["req", "-new", "-x509", "-key", key, "-days", "7300", "-sha256", "-subj", "/CN=Hop Mac", "-out", crt])
        try run("/usr/bin/openssl", ["pkcs12", "-export", "-inkey", key, "-in", crt, "-passout", "pass:hop", "-out", out])
        try fm.setAttributes([.posixPermissions: 0o600], ofItemAtPath: out)
        try fm.moveItem(atPath: out, toPath: p12.path)
    }
}

@discardableResult func run(_ tool: String, _ args: [String]) throws -> String {
    let p = Process()
    p.executableURL = URL(fileURLWithPath: tool)
    p.arguments = args
    p.standardError = FileHandle.nullDevice
    let out = Pipe()
    p.standardOutput = out
    try p.run()
    let text = String(decoding: out.fileHandleForReading.readDataToEndOfFile(), as: UTF8.self)
    p.waitUntilExit()
    guard p.terminationStatus == 0 else {
        throw HopError("\((tool as NSString).lastPathComponent) failed (\(p.terminationStatus))")
    }
    return text
}
