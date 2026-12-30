#!/usr/bin/env bash
# Downloads official Microsoft SDK / WDK NuGet packages needed for cross-compiling
# the UMDF2 user-mode driver. No Microsoft files are committed to the repo.
set -euo pipefail

DEST="${1:-/opt/phonebridge-wdk}"
mkdir -p "$DEST"
cd "$DEST"

SDK_VER=10.0.26100.1
fetch() {
  local url="$1" out="$2"
  if [ ! -f "$out" ]; then
    echo "Downloading $url ..."
    curl -fSL --retry 3 "$url" -o "$out"
  fi
}

fetch "https://api.nuget.org/v3-flatcontainer/microsoft.windows.wdk.x64/$SDK_VER/microsoft.windows.wdk.x64.$SDK_VER.nupkg" wdk.nupkg
fetch "https://api.nuget.org/v3-flatcontainer/microsoft.windows.sdk.cpp.x64/$SDK_VER/microsoft.windows.sdk.cpp.x64.$SDK_VER.nupkg" sdk-x64.nupkg
fetch "https://api.nuget.org/v3-flatcontainer/microsoft.windows.sdk.cpp/$SDK_VER/microsoft.windows.sdk.cpp.$SDK_VER.nupkg" sdk-cpp.nupkg

for pair in "wdk.nupkg wdk" "sdk-x64.nupkg sdk-x64" "sdk-cpp.nupkg sdk-cpp"; do
  set -- $pair
  mkdir -p "$2"
  unzip -q -o "$1" -d "$2"
done
echo "WDK/SDK extracted to $DEST"
