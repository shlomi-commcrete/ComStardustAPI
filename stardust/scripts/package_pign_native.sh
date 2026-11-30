#!/usr/bin/env bash
# ─────────────────────────────────────────────────────────────────────────────
#  package_pign_native.sh
#
#  Rebuilds stardust/prebuilt/pign-native.zip — libpign_jni.so for every ABI,
#  with PigN method 4 (JPEG_JXL) — which normal builds, JitPack included,
#  unpack instead of compiling PigN (see ../build.gradle.kts, unpackPignNative).
#
#  PigN is a plain, git-ignored checkout at stardust/libs/PigN — not a
#  submodule, because JitPack cannot clone the private repo and then never
#  starts a build. Once per machine:
#      git clone git@github.com:commcrete-ltd/PigN.git stardust/libs/PigN
#
#  Nothing runs it automatically: run it when you want a PigN change to ship,
#  then commit the zip. (Until then the build uses the committed zip and only
#  warns that libs/PigN is at a different commit.)
#      git -C stardust/libs/PigN pull            # or check out the PigN commit you want
#      bash stardust/scripts/package_pign_native.sh
#      git add stardust/prebuilt/pign-native.zip
#  The PigN commit the zip came from is recorded inside it, in PIGN_NATIVE.txt.
#
#  Steps: build libjxl per ABI (build_libjxl_android.sh; skipped once built),
#  build the stardust module from source with it, check every ABI's
#  libpign_jni.so has the JNI entry points and libjxl linked in, then zip the
#  stripped libraries with a manifest naming the PigN commit they came from.
#
#  Every radio must run the same PigN build: a receiver without method 4 fails
#  a JPEG that a sender with it recompressed. That is why the libjxl check is a
#  hard failure, not a warning.
#
#  Environment: ANDROID_HOME (or ANDROID_SDK_ROOT) required; JXL_OUT etc. are
#  passed through to build_libjxl_android.sh.
# ─────────────────────────────────────────────────────────────────────────────
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
MODULE="$(dirname "$HERE")"          # stardust/
ROOT="$(dirname "$MODULE")"
PIGN="$MODULE/libs/PigN"
ZIP="$MODULE/prebuilt/pign-native.zip"
ABIS="arm64-v8a armeabi-v7a x86_64"  # must match ndk.abiFilters in build.gradle.kts
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
NDK_VERSION="${JXL_NDK_VERSION:-25.1.8937393}"

[ -n "$SDK" ] || { echo "ANDROID_HOME (or ANDROID_SDK_ROOT) is not set" >&2; exit 1; }
[ -f "$PIGN/CMakeLists.txt" ] || {
    echo "PigN sources missing at $PIGN — run: git clone git@github.com:commcrete-ltd/PigN.git $PIGN" >&2; exit 1; }

# ── 1. libjxl ─────────────────────────────────────────────────────────────────
log="$(mktemp)"; trap 'rm -f "$log"' EXIT
bash "$HERE/build_libjxl_android.sh" | tee "$log"
JXL_PREFIX="$(sed -n 's/^  stardustJxlPrefix=//p' "$log")"
PKG_CONFIG_BIN="$(sed -n 's/^  stardustPkgConfig=//p' "$log")"
[ -n "$JXL_PREFIX" ] || { echo "could not read stardustJxlPrefix from build_libjxl_android.sh" >&2; exit 1; }

# ── 2. stardust from source, with libjxl ─────────────────────────────────────
( cd "$ROOT" && ./gradlew :stardust:assembleRelease \
    -PstardustJxlPrefix="$JXL_PREFIX" -PstardustPkgConfig="$PKG_CONFIG_BIN" )

# ── 3. check, then stage ─────────────────────────────────────────────────────
NM="$(ls "$SDK/ndk/$NDK_VERSION"/toolchains/llvm/prebuilt/*/bin/llvm-nm 2>/dev/null | head -n1)"
[ -x "$NM" ] || { echo "llvm-nm not found in NDK $NDK_VERSION" >&2; exit 1; }

stage="$(mktemp -d)"; trap 'rm -f "$log"; rm -rf "$stage"' EXIT
for abi in $ABIS; do
    # Checked unstripped (full symbol table), shipped stripped.
    full="$(find "$MODULE/build/intermediates/merged_native_libs/release" -path "*/lib/$abi/libpign_jni.so" | head -n1)"
    stripped="$(find "$MODULE/build/intermediates/stripped_native_libs/release" -path "*/lib/$abi/libpign_jni.so" | head -n1)"
    [ -n "$full" ] && [ -n "$stripped" ] || { echo "$abi: libpign_jni.so was not built" >&2; exit 1; }

    syms="$("$NM" "$full")"
    for f in Java_com_commcrete_pign_PigN_nativeCompress Java_com_commcrete_pign_PigN_nativeDecompress; do
        grep -q " T $f\$" <<<"$syms" || { echo "$abi: JNI entry point $f missing" >&2; exit 1; }
    done
    # [Tt]: libjxl may be built with hidden visibility, which leaves its symbols local in the .so.
    grep -qE ' [Tt] JxlEncoder' <<<"$syms" && grep -qE ' [Tt] JxlDecoder' <<<"$syms" \
        || { echo "$abi: libjxl is not linked in — method 4 would be missing" >&2; exit 1; }

    mkdir -p "$stage/$abi"; cp "$stripped" "$stage/$abi/libpign_jni.so"
    echo "== $abi ok"
done

{
    echo "PigN native libraries for stardust — made by stardust/scripts/package_pign_native.sh"
    echo "pign:     $(git -C "$PIGN" describe --always --tags --dirty) ($(git -C "$PIGN" rev-parse HEAD))"
    echo "libjxl:   $(git -C "${JXL_OUT:-$HOME/libjxl-android}/src" describe --tags --always 2>/dev/null || echo unknown)"
    echo "ndk:      $NDK_VERSION"
    echo "stardust: $(git -C "$ROOT" rev-parse --short HEAD)"
    echo "abis:     $ABIS"
    echo "jxl:      yes (method 4, JPEG_JXL)"
} > "$stage/PIGN_NATIVE.txt"

if git -C "$PIGN" describe --always --dirty | grep -q -- '-dirty$'; then
    echo "WARNING: PigN has uncommitted changes; the zip will not be reproducible from a commit." >&2
fi

mkdir -p "$(dirname "$ZIP")"
rm -f "$ZIP"
( cd "$stage" && zip -X -q -r "$ZIP" PIGN_NATIVE.txt $ABIS )
echo
cat "$stage/PIGN_NATIVE.txt"
echo
echo "Wrote $ZIP — commit it."
