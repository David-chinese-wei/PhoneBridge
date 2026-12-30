#!/usr/bin/env bash
# Cross-compiles, validates, catalogs and signs the PhoneBridge UMDF2 virtual touchpad driver.
# Outputs a ready-to-install package into drivers/windows/PhoneBridgeTouchpad/prebuilt/.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(dirname "$HERE")"
WDK_BASE="${PB_WDK_BASE:-/root/.codebuddy/artifact/2f8a7d30-9c21-4f0b-1da8-d551203ef000/wdk}"

# Resolve extracted layouts (either our artifact cache or fetch-wdk.sh output).
WDK_C="${PB_WDK_C:-$WDK_BASE/wdk_pkg/c}"
SDK_INC="${PB_SDK_INC:-$WDK_BASE/sdkcpp_pkg/c/Include/10.0.26100.0}"
SDK_LIB="${PB_SDK_LIB:-$WDK_BASE/sdk_pkg/c}"
SDK_BIN="${PB_SDK_BIN:-$WDK_BASE/sdkcpp_pkg/c/bin/10.0.26100.0/x64}"
WDK_BIN="${PB_WDK_BIN:-$WDK_BASE/wdk_pkg/c/bin/10.0.26100.0}"

SIGN_DIR="${PB_SIGN_DIR:-/root/.phonebridge-signing}"
DRIVER_VERSION="${PB_DRIVER_VERSION:-1.2.4.0}"
DRIVER_DATE="${PB_DRIVER_DATE:-12/30/2026}"
CERT_SUBJECT="${PB_CERT_SUBJECT:-/CN=PhoneBridge Virtual Touchpad Signing (Dianxing)/O=PhoneBridge/C=CN}"

BUILD="$ROOT/build"
PKG="$BUILD/pkg"
rm -rf "$BUILD"
mkdir -p "$PKG" "$SIGN_DIR"
chmod 700 "$SIGN_DIR"

python3 "$HERE/gen_ptp_descriptor.py"

# 1. Self-signed code signing certificate (private key stays ONLY in $SIGN_DIR, never shipped).
if [ ! -f "$SIGN_DIR/key.pem" ] || [ ! -f "$SIGN_DIR/cert.pem" ]; then
  openssl req -x509 -newkey rsa:3072 -sha256 -days 3650 -nodes \
    -keyout "$SIGN_DIR/key.pem" -out "$SIGN_DIR/cert.pem" \
    -subj "$CERT_SUBJECT" \
    -addext "basicConstraints=critical,CA:true" \
    -addext "keyUsage=critical,digitalSignature" \
    -addext "extendedKeyUsage=codeSigning" 2>/dev/null
  openssl pkcs12 -export -out "$SIGN_DIR/cert.pfx" -inkey "$SIGN_DIR/key.pem" -in "$SIGN_DIR/cert.pem" -passout pass:phonebridge
fi
mkdir -p "$ROOT/prebuilt"
openssl x509 -in "$SIGN_DIR/cert.pem" -outform DER -out "$ROOT/prebuilt/PhoneBridgeTouchpad.cer"
openssl x509 -in "$SIGN_DIR/cert.pem" -noout -subject -fingerprint -sha256

# 2. Compile UMDF2 C driver.
UMDF_INC="$WDK_C/Include/wdf/umdf/2.15"
# Linux filesystem is case-sensitive while Windows SDK mixes header name cases.
UMDF_INC="$WDK_C/Include/wdf/umdf/2.15"
CASE_DIR="$BUILD/case-inc"
python3 "$HERE/prepare_headers.py" "$CASE_DIR"   "um=$SDK_INC/um" "shared=$SDK_INC/shared" "ucrt=$SDK_INC/ucrt"   "wdf=$UMDF_INC" "shim=$HERE/msvc-shim"

clang --target=x86_64-pc-windows-msvc -std=c11 -O2 \
  -DUMDF_DRIVER=2 -DUMDF_VERSION_MAJOR=2 -DUMDF_VERSION_MINOR=15 -DUMDF_USING_NTSTATUS \
  -DWIN32_LEAN_AND_MEAN -DUNICODE -D_UNICODE -D_CRT_SECURE_NO_WARNINGS \
  -fno-builtin -fno-stack-protector -fms-compatibility -fms-extensions \
  -Wno-ignored-pragma-intrinsic -Wno-pragma-pack -Wno-deprecated-declarations -Wno-macro-redefined -Wno-ignored-attributes -Wno-microsoft-anon-tag -Wno-microsoft-enum-forward-reference -Wno-switch -Wno-visibility -Wno-nonportable-include-path -Wno-unknown-pragmas \
  -I"$ROOT" -I"$ROOT/package" \
  -I"$CASE_DIR/shim" -I"$CASE_DIR/wdf" -I"$CASE_DIR/um" -I"$CASE_DIR/shared" -I"$CASE_DIR/ucrt" \
  -c "$ROOT/package/PhoneBridgeTP.c" -o "$BUILD/PhoneBridgeTP.obj"

# 3. Link user-mode DLL with WDF UMDF 2.15 stub and inbox VhfUm import library.
lld-link /dll /machine:x64 /out:"$PKG/PhoneBridgeTP.dll" /entry:FxDriverEntryUm \
  /subsystem:windows /nodefaultlib /implib:"$BUILD/PhoneBridgeTP.lib" /release \
  /libpath:"$WDK_C/Lib/wdf/umdf/x64/2.15" \
  /libpath:"$WDK_C/Lib/10.0.26100.0/um/x64" \
  /libpath:"$SDK_LIB/um/x64" \
  /libpath:"$SDK_LIB/ucrt/x64" \
  "$BUILD/PhoneBridgeTP.obj" \
  WdfDriverStubUm.lib VhfUm.lib ntdll.lib mincore.lib ucrt.lib

# Verify only Windows inbox DLLs are imported.
IMPORTS=$(llvm-readobj --coff-imports "$PKG/PhoneBridgeTP.dll" | awk '/^  Name:/ {print tolower($2)}' | sort -u)
echo "Imported DLLs:"; echo "$IMPORTS" | sed 's/^/  /'
for dll in $IMPORTS; do
  case "$dll" in
    vhfum.dll|ntdll.dll|kernel32.dll|api-ms-win-*.dll|ucrtbase.dll) ;;
    *) echo "ERROR: non-inbox DLL import $dll" >&2; exit 1 ;;
  esac
done

# 4. Stamp INF and sign the driver DLL.
cp "$ROOT/package/PhoneBridgeTouchpad.inf" "$PKG/PhoneBridgeTouchpad.inf"
export WINEDEBUG=-all WINEPREFIX="${WINEPREFIX:-/root/.wine}"
wine "$WDK_BIN/x64/stampinf.exe" -f "$(winepath -w "$PKG/PhoneBridgeTouchpad.inf")" \
  -a amd64 -d "$DRIVER_DATE" -v "$DRIVER_VERSION" -c PhoneBridgeTouchpad.cat >/dev/null
grep -E "DriverVer|CatalogFile|NTamd64" "$PKG/PhoneBridgeTouchpad.inf"

osslsigncode sign -key "$SIGN_DIR/key.pem" -certs "$SIGN_DIR/cert.pem" \
  -h sha256 -n "PhoneBridge Virtual Precision Touchpad" \
  -i "https://github.com/David-chinese-wei/PhoneBridge" \
  -in "$PKG/PhoneBridgeTP.dll" -out "$PKG/PhoneBridgeTP.signed.dll" >/dev/null 2>&1
mv "$PKG/PhoneBridgeTP.signed.dll" "$PKG/PhoneBridgeTP.dll"

# 5. Official Inf2Cat signability check (Mono on Linux; /nocat validates INF/OS/DLL without wintrust).
# Mono lowercases file paths on Linux, so stage ONLY INF and DLL in a fully-lowercase directory.
# All temp paths must be all-lowercase and outside mixed-case repo paths for Mono + expand.exe lookup.
CATROOT="/tmp/pbdrv_stage_$$"
SHIMROOT="/tmp/pbdrv_shim_$$"
rm -rf "$CATROOT" "$SHIMROOT"
trap 'rm -rf "$CATROOT" "$SHIMROOT" /tmp/WST*' EXIT
CATPKG="$CATROOT/pkg"
mkdir -p "$CATPKG" "$SHIMROOT"
cp "$PKG/PhoneBridgeTouchpad.inf" "$CATPKG/phonebridgetouchpad.inf"
cp "$PKG/PhoneBridgeTP.dll" "$CATPKG/phonebridgetp.dll"
cat > "$SHIMROOT/expand.exe" <<'EOF'
#!/bin/sh
# Mono on Linux treats backslashes in Inf2Cat temp paths as literal filename characters;
# pass the two arguments through to cp unchanged.
exec cp -f "$1" "$2"
EOF
chmod +x "$SHIMROOT/expand.exe"
INF2CAT="$WDK_BASE/wdk_pkg/c/bin/10.0.26100.0/x86/Inf2Cat.exe"
if command -v mono >/dev/null 2>&1; then
  PATH="$SHIMROOT:$PATH" mono "$INF2CAT" /driver:"$CATPKG" /os:10_x64 /nocat | tee "$BUILD/inf2cat.log"
  python3 -c 'import re,sys; sys.exit(0 if re.search(r"Errors:\s*None", open(sys.argv[1]).read()) else 1)' "$BUILD/inf2cat.log"
else
  echo "WARN: mono not installed, skipping Inf2Cat signability test"
fi
rm -rf "$CATROOT" "$SHIMROOT" /tmp/WST*
trap - EXIT

# 6. Generate and sign the Authenticode catalog (.cat) and cross-verify signature + member digests.
python3 "$HERE/make_catalog.py" \
  --cert "$SIGN_DIR/cert.pem" \
  --key "$SIGN_DIR/key.pem" \
  --out "$PKG/PhoneBridgeTouchpad.cat" \
  "$PKG/PhoneBridgeTouchpad.inf" "$PKG/PhoneBridgeTP.dll"

# 7. Copy to prebuilt folder tracked by git (for build-windows.ps1 on Windows dev machines).
mkdir -p "$ROOT/prebuilt"
cp "$PKG/PhoneBridgeTouchpad.inf" "$PKG/PhoneBridgeTP.dll" "$PKG/PhoneBridgeTouchpad.cat" "$ROOT/prebuilt/"
echo "Driver package ready in $ROOT/prebuilt:"
ls -la "$ROOT/prebuilt"
