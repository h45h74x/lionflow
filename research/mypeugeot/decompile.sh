#!/usr/bin/env bash
# Decompile a MyPeugeot .apkm into out/ (git-ignored). Usage: ./decompile.sh [path-to-apkm]
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
image=lionflow-mypeugeot-decompile

if [ $# -ge 1 ]; then
  apkm="$(realpath "$1")"
else
  shopt -s nullglob; found=("$here"/input/*.apkm); shopt -u nullglob
  [ ${#found[@]} -eq 1 ] || { echo "Put exactly one .apkm in $here/input/ or pass a path (found ${#found[@]})." >&2; exit 1; }
  apkm="${found[0]}"
fi
[ -f "$apkm" ] || { echo "Not found: $apkm" >&2; exit 1; }

docker build -q -t "$image" "$here" >/dev/null

out="$here/out"
rm -rf "$out"  # idempotent: always a clean, complete run
mkdir -p "$out"

# Caps so a decompile can't take the machine down (an uncapped jadx crashed a 16 GB laptop). Override: MEM=6g CPUS=4 ./decompile.sh
mem="${MEM:-4g}"; cpus="${CPUS:-2}"
# Java sizes its heap from the container's memory limit; leave a quarter for everything else.
run() { docker run --rm --memory "$mem" --memory-swap "$mem" --cpus "$cpus" --pids-limit 512 \
  -e JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75" \
  --user "$(id -u):$(id -g)" -v "$out:/work/out" -v "$apkm:/work/in.apkm:ro" "$image" "$@"; }

echo "== unzip .apkm"
run unzip -q -o /work/in.apkm -d out/apks

echo "== native libs (arm64-v8a)"
run sh -c 'mkdir -p out/native && unzip -q -o out/apks/split_config.arm64_v8a.apk "lib/arm64-v8a/*" -d out/native/tmp && mv out/native/tmp/lib/arm64-v8a out/native/ && rm -r out/native/tmp'

echo "== apktool (manifest, resources, strings)"
# apktool warns about drawables that live in the density splits; that is harmless, so the noise goes to a log.
run apktool d -f -s -o out/apktool out/apks/base.apk >"$out/apktool.log" 2>&1 || { tail -20 "$out/apktool.log" >&2; exit 1; }

echo "== jadx (Java sources)"
# --deobf renames only short/invalid obfuscated names (originals stay in "renamed from" comments).
# No --use-source-name-as-class-name-alias: with it, jadx 1.5.7 silently dropped classes (e.g. BOUserService).
# jadx exits 1 when some methods fail to decompile; that is normal. 137 means the memory cap killed it.
set +e
run jadx --deobf --show-bad-code -j "${cpus%.*}" -d out/jadx out/apks/base.apk >"$out/jadx.log" 2>&1
rc=$?
set -e
if [ $rc -ne 0 ] && ! grep -q 'finished with errors' "$out/jadx.log" || grep -q OutOfMemoryError "$out/jadx.log"; then
  echo "jadx failed (exit $rc). If it ran out of memory, retry with e.g. MEM=6g ./decompile.sh" >&2; exit 1
fi
grep -o 'finished with errors, count: [0-9]*' "$out/jadx.log" || true

echo "== jadx per dex (fills gaps)"
# jadx 1.5.7 silently drops ~900 classes (e.g. BOUserService) when given the whole APK, but not when given one dex
# at a time. The per-dex trees are complete but weaker on cross-dex types, so look here when a class is missing above.
run sh -c 'for d in out/apktool/classes*.dex; do n=$(basename "$d" .dex); jadx --deobf -j "$1" -d "out/jadx-perdex/$n" "$d" >"out/jadx-perdex-$n.log" 2>&1; rc=$?; [ $rc -le 3 ] || { echo "jadx failed on $n (exit $rc)" >&2; exit 1; }; done' sh "${cpus%.*}"

echo "== done: $(du -sh "$out" | cut -f1) in $out"
