#!/usr/bin/env bash
set -euo pipefail

APK_PATH="${1:-}"
if [[ -z "$APK_PATH" || ! -f "$APK_PATH" ]]; then
  echo "Usage: $0 <path-to-apk>"
  exit 2
fi

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

unzip -q "$APK_PATH" -d "$TMP_DIR"

# 1. Zero-GMS compliance gate
if grep -rnq "com/google/android/gms" "$TMP_DIR" 2>/dev/null || \
   find "$TMP_DIR" -name "*.dex" -exec grep -l "com/google/android/gms" {} + | grep -q .; then
  echo "ERROR: Forbidden Google Play Services (com.google.android.gms) dependency detected in $APK_PATH"
  exit 1
fi
echo "PASS: Zero GMS dependencies in $APK_PATH"

# 2. 16 KB ELF page-size alignment check for every arm64-v8a .so
READELF_BIN="$(command -v llvm-readobj || command -v readelf || true)"
SO_FILES=()
while IFS= read -r -d '' f; do
  SO_FILES+=("$f")
done < <(find "$TMP_DIR/lib" -name "*.so" -print0 2>/dev/null || true)

if [[ ${#SO_FILES[@]} -eq 0 ]]; then
  echo "PASS: No native .so libraries packaged yet (Phase 1 pure-Kotlin/Java APK; Rust/C++ NDK wired in Phase 2)."
  exit 0
fi

if [[ -z "$READELF_BIN" ]]; then
  echo "ERROR: Neither readelf nor llvm-readobj found to verify 16 KB ELF alignment."
  exit 1
fi

FAILED=0
for so in "${SO_FILES[@]}"; do
  if [[ "$so" == *"arm64-v8a"* || "$so" == *"x86_64"* ]]; then
    if readelf -lW "$so" 2>/dev/null | awk '/LOAD/ { align = $NF; if (strtonum(align) < 16384) exit 1 }'; then
      echo "PASS 16KB: $so"
    else
      echo "FAIL 16KB alignment (<16384): $so"
      FAILED=1
    fi
  fi
done

exit "$FAILED"
