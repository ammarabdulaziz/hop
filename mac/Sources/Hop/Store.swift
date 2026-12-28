import Foundation

let macPort: UInt16 = 47811
let phonePort: UInt16 = 47812

struct Peer: Codable, Equatable {
    var name: String
    var fingerprint: String
    var hosts: [String]
    var port: UInt16
    var secret: String
}

/// Paired phone, kept as a small JSON file so the menu bar app and the CLI share it.
enum Store {
    static let dir: URL = {
        let d = ProcessInfo.processInfo.environment["HOP_HOME"].map { URL(fileURLWithPath: $0) }
            ?? FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent("Hop")
        try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        return d
    }()
    private static let file = dir.appendingPathComponent("peer.json")

    static var peer: Peer? {
        get { (try? Data(contentsOf: file)).flatMap { try? JSONDecoder().decode(Peer.self, from: $0) } }
        set {
            if let newValue, let d = try? JSONEncoder().encode(newValue) { try? d.write(to: file, options: .atomic) }
            else { try? FileManager.default.removeItem(at: file) }
        }
    }
}

/// Test switch: pretend there's no shared network, so only the direct route works.
let forceDirect = ProcessInfo.processInfo.environment["HOP_FORCE_DIRECT"] != nil
/// Android always uses this range for a Wi-Fi Direct network it hosts.
let directSubnet = "192.168.49."

func isTailscale(_ ip: String) -> Bool {
    let p = ip.split(separator: ".").compactMap { Int($0) }
    return p.count == 4 && p[0] == 100 && (64...127).contains(p[1])
}

/// This Mac's LAN addresses first, then its Tailscale address.
func localHosts() -> [String] {
    var out: [String] = []
    var head: UnsafeMutablePointer<ifaddrs>?
    guard getifaddrs(&head) == 0 else { return [] }
    defer { freeifaddrs(head) }
    var cur = head
    while let i = cur?.pointee {
        cur = i.ifa_next
        guard let sa = i.ifa_addr, sa.pointee.sa_family == UInt8(AF_INET), i.ifa_flags & UInt32(IFF_UP) != 0 else { continue }
        var buf = [CChar](repeating: 0, count: Int(NI_MAXHOST))
        getnameinfo(sa, socklen_t(sa.pointee.sa_len), &buf, socklen_t(buf.count), nil, 0, NI_NUMERICHOST)
        let ip = String(cString: buf)
        let name = String(cString: i.ifa_name)
        if name.hasPrefix("en") && !ip.hasPrefix("169.254.") && !ip.hasPrefix(directSubnet) || isTailscale(ip) { out.append(ip) }
    }
    return out.sorted { !isTailscale($0) && isTailscale($1) }
}

func macName() -> String { Host.current().localizedName ?? "Mac" }
