import AppKit

setvbuf(stdout, nil, _IOLBF, 0)
let args = Array(CommandLine.arguments.dropFirst())

func cli(_ work: @escaping (Client) async throws -> Void) -> Never {
    Task {
        do { try await work(Client(identity: Identity.loadOrCreate(in: Store.dir))); exit(0) }
        catch { FileHandle.standardError.write(Data("hop: \(error.localizedDescription)\n".utf8)); exit(1) }
    }
    dispatchMain()
}

switch args.first {
case "send" where args.count > 1:
    cli { c in
        let t0 = Date()
        var bytes: Int64 = 0
        try await c.send(files: args.dropFirst().map { URL(fileURLWithPath: $0) }, direct: false) { d, _ in bytes = d }
        let s = Date().timeIntervalSince(t0)
        print(String(format: "Sent %.1f MB in %.1fs (%.1f MB/s)", Double(bytes) / 1e6, s, Double(bytes) / 1e6 / s))
    }
case "text" where args.count > 1:
    cli { try await $0.send(text: args.dropFirst().joined(separator: " "), direct: false); print("Sent") }
case "ping":
    cli { try await $0.hello(); print("\(Store.peer!.name) is reachable") }
case "serve": // headless receiver: hop serve [folder]
    do {
        let folder = URL(fileURLWithPath: args.count > 1 ? args[1] : ".")
        let s = Server(identity: try Identity.loadOrCreate(in: Store.dir), folder: folder) { e in
            if case .progress = e { return }
            print(e)
        }
        try s.start { print($0 ?? "listening") }
        print(s.newPairing().url)
        withExtendedLifetime(s) { dispatchMain() }
    } catch { print(error.localizedDescription); exit(1) }
case "send", "text", "help", "--help", "-h":
    print("usage: Hop send <file>… | text <text> | ping | serve [folder]")
default:
    MainActor.assumeIsolated {
        let app = NSApplication.shared
        let delegate = AppDelegate()
        app.delegate = delegate
        app.setActivationPolicy(.accessory)
        withExtendedLifetime(delegate) { app.run() }
    }
}
