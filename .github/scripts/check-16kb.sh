#!/usr/bin/env bash
# Google Play wants every native library 16 KB aligned (phones with 16 KB memory pages). Lists each library in the
# APK with its alignment, and fails when one isn't. Usage: check-16kb.sh app.apk
set -u
apk="$1"
dir=$(mktemp -d)
unzip -q -o "$apk" 'lib/*' -d "$dir" 2>/dev/null || { echo "No native libraries in $apk"; exit 0; }
readelf=$(ls "${ANDROID_NDK_LATEST_HOME:-/nonexistent}"/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf 2>/dev/null || command -v readelf)
bad=0
for so in $(find "$dir/lib" -name '*.so' | sort); do
  abi=$(basename "$(dirname "$so")")
  # Only the 64-bit ones count (arm64-v8a, x86_64).
  case "$abi" in arm64-v8a|x86_64) ;; *) continue ;; esac
  min=$("$readelf" -lW "$so" | awk '$1=="LOAD"{print $NF}' | sort -u | python3 -c 'import sys; v=[int(x,16) for x in sys.stdin.read().split()]; print(min(v) if v else 0)')
  if [ "$min" -ge 16384 ]; then echo "ok    $abi/$(basename "$so") (align $min)"; else echo "NOT 16 KB  $abi/$(basename "$so") (align $min)"; bad=1; fi
done
# The libraries must also sit uncompressed on 16 KB boundaries in the APK (zipalign -P 16).
za=$(ls "${ANDROID_HOME:-/nonexistent}"/build-tools/*/zipalign 2>/dev/null | sort -V | tail -1)
if [ -n "$za" ]; then "$za" -c -P 16 -v 4 "$apk" | grep -E "lib/.*\.so" | grep -v "(OK" | head -20 && bad=1 || true; fi
exit $bad
