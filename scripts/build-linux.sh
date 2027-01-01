#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
VERSION="${1:-1.2.28}"
DIST="$ROOT/dist"
PUB="$DIST/PhoneBridge-linux-x64"
APPDIR="/tmp/phonebridge-appdir-$VERSION"
TOOL="/tmp/pb-appimagetool.AppImage"

echo "==> PhoneBridge Linux 打包 $VERSION"
mkdir -p "$DIST"
rm -rf "$PUB" "$APPDIR"

echo "==> 发布自包含 linux-x64 程序"
dotnet publish "$ROOT/linux/PhoneBridge.Linux/PhoneBridge.Linux.csproj" \
  -c Release -r linux-x64 --self-contained true -p:PublishReadyToRun=false \
  --nologo -o "$PUB"

cp "$ROOT/linux/PhoneBridge.Linux/Assets/phonebridge.desktop" "$PUB/"
cp "$ROOT/linux/PhoneBridge.Linux/Assets/phonebridge.png" "$PUB/"
cp "$ROOT/README.md" "$PUB/"
cp "$ROOT/LICENSE" "$PUB/"

echo "==> 生成 tar.gz"
rm -f "$DIST/PhoneBridge-$VERSION-linux-x64.tar.gz"
tar -czf "$DIST/PhoneBridge-$VERSION-linux-x64.tar.gz" -C "$DIST" PhoneBridge-linux-x64

echo "==> 生成 AppImage"
mkdir -p "$APPDIR/usr/lib/phonebridge" "$APPDIR/usr/share/applications" "$APPDIR/usr/share/icons/hicolor/256x256/apps"
cp -a "$PUB/." "$APPDIR/usr/lib/phonebridge/"
cp "$ROOT/linux/PhoneBridge.Linux/Assets/phonebridge.desktop" "$APPDIR/usr/share/applications/phonebridge.desktop"
cp "$ROOT/linux/PhoneBridge.Linux/Assets/phonebridge.desktop" "$APPDIR/phonebridge.desktop"
cp "$ROOT/linux/PhoneBridge.Linux/Assets/phonebridge.png" "$APPDIR/usr/share/icons/hicolor/256x256/apps/phonebridge.png"
cp "$ROOT/linux/PhoneBridge.Linux/Assets/phonebridge.png" "$APPDIR/phonebridge.png"
chmod -R a+rX "$APPDIR"
cat > "$APPDIR/AppRun" <<'EOF'
#!/usr/bin/env bash
HERE="$(dirname "$(readlink -f "$0")")"
export LD_LIBRARY_PATH="$HERE/usr/lib/phonebridge:${LD_LIBRARY_PATH:-}"
exec "$HERE/usr/lib/phonebridge/PhoneBridge" "$@"
EOF
chmod +x "$APPDIR/AppRun" "$APPDIR/usr/lib/phonebridge/PhoneBridge"

if [ ! -f "$TOOL" ]; then
  curl -fL --max-time 180 -o "$TOOL" \
    "https://github.com/AppImage/appimagetool/releases/download/continuous/appimagetool-x86_64.AppImage"
  chmod +x "$TOOL"
fi
rm -f "$DIST/PhoneBridge-$VERSION-linux-x64.AppImage"
RUNTIME="/tmp/pb-runtime-x86_64"
if [ ! -f "$RUNTIME" ]; then
  curl -fL --max-time 180 -o "$RUNTIME" \
    "https://github.com/AppImage/type2-runtime/releases/download/continuous/runtime-x86_64" || true
fi
if [ -s "$RUNTIME" ]; then
  "$TOOL" --appimage-extract-and-run --runtime-file "$RUNTIME" "$APPDIR" "$DIST/PhoneBridge-$VERSION-linux-x64.AppImage"
else
  "$TOOL" --appimage-extract-and-run "$APPDIR" "$DIST/PhoneBridge-$VERSION-linux-x64.AppImage"
fi

echo "==> 生成 deb"
DEBDIR="/tmp/phonebridge-deb-$VERSION"
rm -rf "$DEBDIR"
mkdir -p "$DEBDIR/DEBIAN" "$DEBDIR/usr/lib/phonebridge" "$DEBDIR/usr/bin" \
         "$DEBDIR/usr/share/applications" "$DEBDIR/usr/share/icons/hicolor/256x256/apps" \
         "$DEBDIR/lib/udev/rules.d"
cp -a "$PUB/." "$DEBDIR/usr/lib/phonebridge/"
cat > "$DEBDIR/usr/bin/phonebridge" <<'EOF'
#!/usr/bin/env bash
exec /usr/lib/phonebridge/PhoneBridge "$@"
EOF
chmod +x "$DEBDIR/usr/bin/phonebridge" "$DEBDIR/usr/lib/phonebridge/PhoneBridge"
cp "$ROOT/linux/PhoneBridge.Linux/Assets/phonebridge.desktop" "$DEBDIR/usr/share/applications/phonebridge.desktop"
cp "$ROOT/linux/PhoneBridge.Linux/Assets/phonebridge.png" "$DEBDIR/usr/share/icons/hicolor/256x256/apps/phonebridge.png"
cat > "$DEBDIR/lib/udev/rules.d/99-phonebridge-uinput.rules" <<'EOF'
KERNEL=="uinput", GROUP="plugdev", MODE="0660"
EOF
cat > "$DEBDIR/DEBIAN/control" <<EOF
Package: phonebridge
Version: $VERSION
Section: utils
Priority: optional
Architecture: amd64
Maintainer: 点星科技 <xwei88390@gmail.com>
Description: PhoneBridge Linux desktop client
 Share Android phone camera, microphone, speaker, trackpad and keyboard over
 Wi-Fi, USB or Bluetooth RFCOMM (BT 4.2+ compatible).
Depends: libx11-6, libxtst6, bluez
EOF
dpkg-deb --build --root-owner-group "$DEBDIR" "$DIST/phonebridge_${VERSION}_amd64.deb"

rm -rf "$APPDIR" "$DEBDIR"
echo "==> 完成："
ls -lh "$DIST/PhoneBridge-$VERSION-linux-x64.tar.gz" \
       "$DIST/PhoneBridge-$VERSION-linux-x64.AppImage" \
       "$DIST/phonebridge_${VERSION}_amd64.deb"
