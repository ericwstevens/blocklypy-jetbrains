#!/bin/zsh
# Run a Node command as a tiny macOS app bundle that declares NSBluetoothAlwaysUsageDescription.
#
# Why: macOS (TCC) attributes Bluetooth use to the "responsible" app. A node started from a shell
# inside an app without that key (Claude Code, some terminals) is killed with SIGABRT. Launching
# through LaunchServices (`open`) makes this bundle responsible instead. The first run shows a
# one-time "BlocklyPy BLE Host would like to use Bluetooth" prompt that a person must approve.
#
# Usage: tools/hw-tests/ble-host.sh <script.js> [args...]   (stdout/stderr are relayed, exit code is not)
# Example: tools/hw-tests/ble-host.sh dist/bridge.js --selftest scan
set -e
ROOT=${0:A:h:h:h}
APP="$ROOT/build/ble-host/BlocklyPyBleHost.app"
NODE=${JBPORT_NODE:-$(command -v node)}
if [[ ! -x "$APP/Contents/MacOS/run" ]]; then
  mkdir -p "$APP/Contents/MacOS"
  cat > "$APP/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>CFBundleIdentifier</key><string>dev.jbport.blehost</string>
<key>CFBundleName</key><string>BlocklyPy BLE Host</string>
<key>CFBundleExecutable</key><string>run</string>
<key>CFBundlePackageType</key><string>APPL</string>
<key>LSUIElement</key><true/>
<key>NSBluetoothAlwaysUsageDescription</key><string>Connects to LEGO hubs for BlocklyPy hardware tests.</string>
</dict></plist>
PLIST
  cat > "$APP/Contents/MacOS/run" <<'RUN'
#!/bin/zsh
cd "$JBPORT_CWD" || exit 1
"$JBPORT_NODE" "$@"
echo "[ble-host] exit code $?" >&2
RUN
  chmod +x "$APP/Contents/MacOS/run"
  codesign -s - --force "$APP" >/dev/null 2>&1 || true
fi
OUT=$(mktemp -t blehost)
open -W -n --stdout "$OUT" --stderr "$OUT" --env JBPORT_CWD="$PWD" --env JBPORT_NODE="$NODE" "$APP" --args "$@"
cat "$OUT"; rm -f "$OUT"
