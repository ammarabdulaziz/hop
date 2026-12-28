#!/bin/sh
# Builds Hop.app next to this script.
set -e
cd "$(dirname "$0")"
APP=Hop.app
EXT="$APP/Contents/PlugIns/HopShare.appex"
SWIFT="swiftc -O -swift-version 5 -target arm64-apple-macosx15.0"
rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources" "$EXT/Contents/MacOS" "$EXT/Contents/Resources"
$SWIFT Sources/Hop/*.swift -o "$APP/Contents/MacOS/Hop"
$SWIFT -application-extension -parse-as-library -module-name HopShare -Xlinker -e -Xlinker _NSExtensionMain \
    Sources/Share/*.swift -o "$EXT/Contents/MacOS/HopShare"
cp Info.plist "$APP/Contents/Info.plist"
cp Share-Info.plist "$EXT/Contents/Info.plist"
cp AppIcon.icns "$APP/Contents/Resources/"
cp AppIcon.icns "$EXT/Contents/Resources/"
codesign --force --sign - --entitlements Share.entitlements "$EXT"
codesign --force --sign - "$APP"
echo "Built $PWD/$APP"
