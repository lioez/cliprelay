#!/usr/bin/env bash
# 打出独立一体化 build/剪贴桥.app（内置 Rust cliprelay 内核 + SwiftUI 主界面 + 菜单栏 + 轻量模式）。
# 可执行文件名仍是 ClipRelayMenuBar（ASCII，便于脚本与 pgrep），
# 内置内核放在 Contents/MacOS/cliprelay，对外显示名走 Info.plist 的 CFBundleDisplayName = 剪贴桥。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../.." && pwd)"
cd "$SCRIPT_DIR/.."

APP_NAME="ClipRelayMenuBar"
DISPLAY_NAME="剪贴桥"
BUNDLE_ID="com.loez.cliprelay.menubar"
VERSION="0.4.0"
BUILD_NUMBER="41"
APP_DIR="build/$DISPLAY_NAME.app"

CLI_BIN="${CLIPRELAY_CLI_BIN:-$REPO_ROOT/target/release/cliprelay}"
if [ ! -x "$CLI_BIN" ]; then
  echo "==> cargo build --release -p cliprelay-cli"
  (
    cd "$REPO_ROOT"
    RUSTFLAGS="${RUSTFLAGS:---remap-path-prefix=$HOME=/build --remap-path-prefix=$PWD=/src}" \
      cargo build --release -p cliprelay-cli
  )
fi

echo "==> swift build -c release"
swift build -c release --product "$APP_NAME"

BIN_DIR="$(swift build -c release --show-bin-path)"
BIN="$BIN_DIR/$APP_NAME"
if [ ! -x "$BIN" ]; then
  echo "error: 找不到可执行文件 $BIN" >&2
  exit 1
fi

echo "==> 组装独立一体化 $APP_DIR"
rm -rf "$APP_DIR"
mkdir -p "$APP_DIR/Contents/MacOS" "$APP_DIR/Contents/Resources"
bash "$REPO_ROOT/android/usb/build.sh" "$APP_DIR/Contents/Resources/ClipRelayUsb.dex"
mkdir -p build/ClipRelay.iconset
swiftc scripts/render-icon.swift Sources/ClipRelayMenuBar/RelayMark.swift -o build/render-icon
build/render-icon build/ClipRelay.iconset
iconutil -c icns build/ClipRelay.iconset -o "$APP_DIR/Contents/Resources/ClipRelay.icns"

cp "$BIN" "$APP_DIR/Contents/MacOS/$APP_NAME"
strip -S "$APP_DIR/Contents/MacOS/$APP_NAME"

cp "$CLI_BIN" "$APP_DIR/Contents/MacOS/cliprelay"
chmod 0755 "$APP_DIR/Contents/MacOS/cliprelay"
strip -S "$APP_DIR/Contents/MacOS/cliprelay" || true

cat > "$APP_DIR/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>CFBundleDevelopmentRegion</key>
	<string>zh_CN</string>
	<key>CFBundleDisplayName</key>
	<string>$DISPLAY_NAME</string>
	<key>CFBundleName</key>
	<string>$DISPLAY_NAME</string>
	<key>LSHasLocalizedDisplayName</key>
	<true/>
	<key>CFBundleExecutable</key>
	<string>$APP_NAME</string>
	<key>CFBundleIconFile</key>
	<string>ClipRelay.icns</string>
	<key>CFBundleIdentifier</key>
	<string>$BUNDLE_ID</string>
	<key>CFBundleInfoDictionaryVersion</key>
	<string>6.0</string>
	<key>CFBundlePackageType</key>
	<string>APPL</string>
	<key>CFBundleShortVersionString</key>
	<string>$VERSION</string>
	<key>CFBundleVersion</key>
	<string>$BUILD_NUMBER</string>
	<key>LSMinimumSystemVersion</key>
	<string>13.0</string>
	<key>LSUIElement</key>
	<true/>
	<key>NSHighResolutionCapable</key>
	<true/>
	<key>NSHumanReadableCopyright</key>
	<string>AGPL-3.0-or-later</string>
	<key>CFBundleURLTypes</key>
	<array>
		<dict>
			<key>CFBundleURLName</key>
			<string>ClipRelay Action</string>
			<key>CFBundleURLSchemes</key>
			<array>
				<string>cliprelay</string>
			</array>
		</dict>
	</array>
	<key>NSServices</key>
	<array>
		<dict>
			<key>NSMenuItem</key>
			<dict>
				<key>default</key>
				<string>用剪贴桥发送</string>
			</dict>
			<key>NSMessage</key>
			<string>sendFileService</string>
			<key>NSPortName</key>
			<string>剪贴桥</string>
			<key>NSSendTypes</key>
			<array>
				<string>public.file-url</string>
				<string>NSFilenamesPboardType</string>
			</array>
			<key>NSSendFileTypes</key>
			<array>
				<string>public.item</string>
			</array>
		</dict>
	</array>
</dict>
</plist>
PLIST

printf 'APPL????' > "$APP_DIR/Contents/PkgInfo"

echo "==> 构建访达右键扩展 ClipRelayFinderSync.appex"
EXT_ID="$BUNDLE_ID.findersync"
EXT_DIR="$APP_DIR/Contents/PlugIns/ClipRelayFinderSync.appex"
mkdir -p "$EXT_DIR/Contents/MacOS" "$EXT_DIR/Contents/Resources"
swiftc -O -target arm64-apple-macos13.0 \
  -framework Cocoa -framework FinderSync \
  -emit-executable -Xlinker -e -Xlinker _NSExtensionMain \
  "FinderSync/ClipRelayFinderSync.swift" \
  -o "$EXT_DIR/Contents/MacOS/ClipRelayFinderSync"
strip -S "$EXT_DIR/Contents/MacOS/ClipRelayFinderSync" || true
cp "$APP_DIR/Contents/Resources/ClipRelay.icns" "$EXT_DIR/Contents/Resources/ClipRelay.icns"
cat > "$EXT_DIR/Contents/Info.plist" <<EXTPLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>CFBundleDevelopmentRegion</key>
	<string>zh_CN</string>
	<key>CFBundleDisplayName</key>
	<string>用剪贴桥发送</string>
	<key>CFBundleExecutable</key>
	<string>ClipRelayFinderSync</string>
	<key>CFBundleIconFile</key>
	<string>ClipRelay.icns</string>
	<key>CFBundleIdentifier</key>
	<string>$EXT_ID</string>
	<key>CFBundleInfoDictionaryVersion</key>
	<string>6.0</string>
	<key>CFBundleName</key>
	<string>ClipRelayFinderSync</string>
	<key>CFBundlePackageType</key>
	<string>XPC!</string>
	<key>CFBundleShortVersionString</key>
	<string>$VERSION</string>
	<key>CFBundleVersion</key>
	<string>$BUILD_NUMBER</string>
	<key>LSMinimumSystemVersion</key>
	<string>13.0</string>
	<key>NSExtension</key>
	<dict>
		<key>NSExtensionAttributes</key>
		<dict/>
		<key>NSExtensionPointIdentifier</key>
		<string>com.apple.FinderSync</string>
		<key>NSExtensionPrincipalClass</key>
		<string>ClipRelayFinderSync</string>
	</dict>
</dict>
</plist>
EXTPLIST

echo "==> codesign (ad-hoc)"
codesign --force --sign - "$APP_DIR/Contents/MacOS/cliprelay"
codesign --force --sign - --entitlements "FinderSync/ClipRelayFinderSync.entitlements" "$EXT_DIR"
codesign --force --sign - "$APP_DIR"
codesign --verify --deep --strict "$APP_DIR"

echo "==> 产出: $(pwd)/$APP_DIR"
