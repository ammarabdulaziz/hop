#!/bin/sh
# Builds both downloads into dist/. Use the same version in android/app/build.gradle.kts and both mac plists.
set -e
cd "$(dirname "$0")"
[ -f android/keystore.properties ] || { echo "android/keystore.properties is missing. Without the original key, updates can't install over the app."; exit 1; }
version() { plutil -extract CFBundleShortVersionString raw "$1"; }
V=$(version mac/Info.plist)
[ "$V" = "$(version mac/Share-Info.plist)" ] && grep -q "versionName = \"$V\"" android/app/build.gradle.kts || { echo "The versions don't match."; exit 1; }
rm -rf dist && mkdir dist

(cd android && ./gradlew :app:assembleRelease -q --console=plain)
cp android/app/build/outputs/apk/release/app-release.apk dist/Hop-android.apk

mac/build.sh
STAGE=$(mktemp -d)
trap 'rm -rf "$STAGE"' EXIT
mv mac/Hop.app "$STAGE/Hop.app" # a second copy here could take over the Share menu entry
ln -s /Applications "$STAGE/Applications"
hdiutil create -quiet -volname Hop -srcfolder "$STAGE" -format UDZO dist/Hop-mac.dmg
echo "Hop $V:"
ls -lh dist
