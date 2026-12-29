<img src="assets/icon.svg" width="64" height="64" alt="">

# Hop

Sends files, links and text between a Mac and an Android phone. No accounts or servers.

- `mac/` – menu bar app. `./build.sh` makes `Hop.app` (Command Line Tools are enough; macOS 15+).
  Copy it to `~/Applications`. It includes the Share menu extension, "Send to Phone".
- `android/` – phone app. `./gradlew assembleRelease` (Android 14+).

![A photo shared from an Android phone arriving in Downloads on a Mac](assets/to-mac.webp)

## Install

Both files are on the [latest release](../../releases/latest).

- **Android 14 or newer:** download `Hop-android.apk` on the phone and open it.
- **Mac with Apple silicon, macOS 15 or newer:** open `Hop-mac.dmg` and drag Hop to Applications. It isn't signed by Apple, so you may
  need System Settings > Privacy & Security > Open Anyway the first time.

Then scan the code from the Mac with Hop on the phone. Each Mac pairs with one phone.

## How it connects
1. Any shared network: every known address is tried at once, LAN before Tailscale. Bonjour covers changed addresses.
2. No shared network, but nearby: Bluetooth LE finds the phone, the phone opens a Wi-Fi Direct network, the Mac joins it
   for the transfer and then goes back to its own Wi-Fi. Only used for something you just sent or tapped "Send now" on.
3. Neither: the item is queued and goes when route 1 works again.

Both sides use TLS 1.3 with certificates pinned during pairing. The QR code holds a one-time secret that also
authenticates the Bluetooth messages and derives the direct network's name and password.

## Command line
`Hop.app/Contents/MacOS/Hop send <file>… | text <text> | ping | serve [folder]`

`HOP_FORCE_DIRECT=1` ignores shared networks, for testing route 2. `HOP_HOME` uses a separate pairing.

## Release
`./release.sh` builds both downloads into `dist/`. It needs `android/keystore.properties` with `storeFile`, `storePassword`, `keyAlias`
and `keyPassword`. Without that file, `./gradlew assembleRelease` signs with your debug key, and such a build can't update the official one.

The pictures in `assets/` are drawn in `assets/scenes.html` (open it with `#to-mac` or `#to-phone` at 1680 by 1120).

## License

[MIT](LICENSE)
