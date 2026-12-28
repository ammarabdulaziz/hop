import CoreBluetooth
import CryptoKit
import CoreWLAN
import Foundation

/// AirDrop-style path for when the two devices share no usable network:
/// Bluetooth LE finds the phone, the phone opens a Wi-Fi Direct network, this Mac joins it.
/// Everything (BLE ids, network name, password) is derived from the secret in the pairing code.
final class Nearby: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate, @unchecked Sendable {
    enum Op: UInt8 { case up = 1, ready, joined, down, failed }

    private let key: SymmetricKey
    private let service: CBUUID, characteristic: CBUUID
    private let ssid: String, password: String
    private let onNear: (Bool) -> Void
    private let q = DispatchQueue(label: "hop.ble")
    private var central: CBCentralManager!
    private var peripheral: CBPeripheral?
    private var pipe: CBCharacteristic?
    private var lastSeen: UInt64 = 0, lastSent: UInt64 = 0
    private var waiter: CheckedContinuation<String, Error>?
    private var joinedNetwork = false
    private var stopped = false

    init(secret: String, onNear: @escaping (Bool) -> Void) {
        let k = SymmetricKey(data: Data(secret.utf8))
        func derive(_ label: String) -> [UInt8] { Array(HMAC<SHA256>.authenticationCode(for: Data(label.utf8), using: k)) }
        func hex(_ b: ArraySlice<UInt8>) -> String { b.map { String(format: "%02x", $0) }.joined() }
        key = k
        service = CBUUID(data: Data(derive("service").prefix(16)))
        characteristic = CBUUID(data: Data(derive("characteristic").prefix(16)))
        ssid = "DIRECT-hp-" + hex(derive("ssid").prefix(4))
        password = hex(derive("password").prefix(12))
        self.onNear = onNear
        super.init()
        central = CBCentralManager(delegate: self, queue: q)
    }

    var isNear: Bool { q.sync { pipe != nil } }

    func stop() {
        q.async {
            self.stopped = true
            self.leave()
            self.central.stopScan()
            if let p = self.peripheral { self.central.cancelPeripheralConnection(p) }
        }
    }

    /// Asks the phone for a direct network, joins it, and returns the phone's address on it.
    func openLink() async throws -> String {
        let timeout = Task { try await Task.sleep(for: .seconds(50)); q.async { self.resolve(.failure(HopError("The direct connection timed out"))) } }
        defer { timeout.cancel() }
        return try await withCheckedThrowingContinuation { k in
            q.async {
                self.resolve(.failure(HopError("Replaced by a newer request")))
                self.waiter = k
                self.write(.up)
            }
        }
    }

    func closeLink() { q.async { self.write(.down); self.leave() } }

    private func resolve(_ r: Result<String, Error>) { waiter?.resume(with: r); waiter = nil }

    // MARK: messages: op(1) time(5) ip(4) tag(10) = 20 bytes, the smallest BLE payload

    private static let epoch = 1_767_225_600_000.0 // 2026-01-01
    private func now() -> UInt64 { UInt64(max(0, Date().timeIntervalSince1970 * 1000 - Self.epoch)) }
    private func tag(_ from: String, _ body: Data) -> Data {
        Data(HMAC<SHA256>.authenticationCode(for: Data(from.utf8) + body, using: key)).prefix(10)
    }

    private func write(_ op: Op, ip: String = "0.0.0.0") {
        guard let peripheral, let pipe else { return resolve(.failure(HopError("Your phone isn't nearby"))) }
        lastSent = max(now(), lastSent + 1)
        var body = Data([op.rawValue])
        for shift in stride(from: 32, through: 0, by: -8) { body.append(UInt8(truncatingIfNeeded: lastSent >> UInt64(shift))) }
        body.append(contentsOf: ip.split(separator: ".").compactMap { UInt8($0) })
        peripheral.writeValue(body + tag("mac", body), for: pipe, type: .withResponse)
    }

    private func parse(_ d: Data) -> (Op, String)? {
        let d = Data(d)
        guard d.count == 20, tag("phone", d.prefix(10)) == d.suffix(10), let op = Op(rawValue: d[0]) else { return nil }
        let t = d[1...5].reduce(UInt64(0)) { $0 << 8 | UInt64($1) }
        // Reject replays: must be recent and newer than anything seen before.
        guard t > lastSeen, abs(Int64(t) - Int64(now())) < 120_000 else { return nil }
        lastSeen = t
        return (op, d[6...9].map(String.init).joined(separator: "."))
    }

    private func received(_ op: Op, _ ip: String) {
        switch op {
        case .ready:
            joinedNetwork = true
            Task {
                let mine = await MacWifi.join(ssid, password, sameSubnetAs: ip)
                q.async {
                    if let mine {
                        self.write(.joined, ip: mine)
                        self.resolve(.success(ip))
                    } else {
                        self.write(.failed)
                        self.resolve(.failure(HopError("This Mac couldn't join the direct connection")))
                        self.leave()
                    }
                }
            }
        case .down: leave()
        case .failed: resolve(.failure(HopError("Your phone couldn't start a direct connection"))); leave()
        case .up, .joined: break
        }
    }

    private func leave() {
        guard joinedNetwork else { return }
        joinedNetwork = false
        Task { await MacWifi.leave(ssid) }
    }

    // MARK: CoreBluetooth

    private func scan() {
        guard !stopped, central.state == .poweredOn else { return }
        central.scanForPeripherals(withServices: [service])
    }

    private func lost() {
        let was = pipe != nil
        peripheral = nil
        pipe = nil
        resolve(.failure(HopError("Lost Bluetooth contact with your phone")))
        if was { onNear(false) }
        q.asyncAfter(deadline: .now() + 1) { self.scan() }
    }

    func centralManagerDidUpdateState(_ c: CBCentralManager) {
        if c.state == .poweredOn { scan() } else if peripheral != nil { lost() }
    }
    func centralManager(_ c: CBCentralManager, didDiscover p: CBPeripheral, advertisementData: [String: Any], rssi: NSNumber) {
        guard peripheral == nil else { return }
        c.stopScan()
        peripheral = p
        p.delegate = self
        c.connect(p)
        q.asyncAfter(deadline: .now() + 10) { // connects have no timeout of their own
            if self.peripheral === p, self.pipe == nil { c.cancelPeripheralConnection(p); self.lost() }
        }
    }
    func centralManager(_ c: CBCentralManager, didConnect p: CBPeripheral) { p.discoverServices([service]) }
    func centralManager(_ c: CBCentralManager, didFailToConnect p: CBPeripheral, error: Error?) { if peripheral === p { lost() } }
    func centralManager(_ c: CBCentralManager, didDisconnectPeripheral p: CBPeripheral, error: Error?) { if peripheral === p { lost() } }
    func peripheral(_ p: CBPeripheral, didDiscoverServices error: Error?) {
        guard let s = p.services?.first(where: { $0.uuid == service }) else { return central.cancelPeripheralConnection(p) }
        p.discoverCharacteristics([characteristic], for: s)
    }
    func peripheral(_ p: CBPeripheral, didDiscoverCharacteristicsFor s: CBService, error: Error?) {
        guard let ch = s.characteristics?.first(where: { $0.uuid == characteristic }) else { return central.cancelPeripheralConnection(p) }
        p.setNotifyValue(true, for: ch)
    }
    func peripheral(_ p: CBPeripheral, didUpdateNotificationStateFor ch: CBCharacteristic, error: Error?) {
        guard ch.isNotifying else { return central.cancelPeripheralConnection(p) }
        pipe = ch
        onNear(true)
    }
    func peripheral(_ p: CBPeripheral, didUpdateValueFor ch: CBCharacteristic, error: Error?) {
        if let d = ch.value, let (op, ip) = parse(d) { received(op, ip) }
    }
    func peripheral(_ p: CBPeripheral, didModifyServices s: [CBService]) { central.cancelPeripheralConnection(p) }
}

/// Joins and leaves the phone's temporary network. Uses networksetup because it needs neither
/// admin rights nor Location access, unlike scanning through CoreWLAN.
enum MacWifi {
    private static let device = CWWiFiClient.shared().interface()?.interfaceName ?? "en0"

    static func address() -> String? {
        var buf: String?
        var head: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&head) == 0 else { return nil }
        defer { freeifaddrs(head) }
        var cur = head
        while let i = cur?.pointee {
            cur = i.ifa_next
            guard String(cString: i.ifa_name) == device, let sa = i.ifa_addr, sa.pointee.sa_family == UInt8(AF_INET) else { continue }
            var b = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            getnameinfo(sa, socklen_t(sa.pointee.sa_len), &b, socklen_t(b.count), nil, 0, NI_NUMERICHOST)
            buf = String(cString: b)
        }
        return buf
    }

    static func join(_ ssid: String, _ password: String, sameSubnetAs ip: String) async -> String? {
        let subnet = ip.split(separator: ".").prefix(3).joined(separator: ".") + "."
        let deadline = Date().addingTimeInterval(35)
        while Date() < deadline {
            // networksetup is silent on success and exits 0 either way. A freshly created network
            // can take a scan or two to show up, so go straight back round when it isn't found.
            let said = (try? run("/usr/sbin/networksetup", ["-setairportnetwork", device, ssid, password])) ?? "failed"
            guard said.isEmpty else { try? await Task.sleep(for: .milliseconds(300)); continue }
            for _ in 0..<16 {
                if let a = address(), a.hasPrefix(subnet) { return a }
                try? await Task.sleep(for: .milliseconds(250))
            }
        }
        return nil
    }

    static func leave(_ ssid: String) async {
        try? run("/usr/sbin/networksetup", ["-removepreferredwirelessnetwork", device, ssid])
        // Toggling Wi-Fi makes macOS go straight back to the usual network.
        try? run("/usr/sbin/networksetup", ["-setairportpower", device, "off"])
        try? await Task.sleep(for: .milliseconds(500))
        try? run("/usr/sbin/networksetup", ["-setairportpower", device, "on"])
    }
}
