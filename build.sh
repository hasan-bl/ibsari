#!/bin/bash
# Builds Ibsari from this repo, with the checks that caught real bugs before.
# No Gradle: aapt2 + javac + d8 + apksigner, and NDK clang for the JNI wrapper.
#
# Env (all required except VERSION):
#   ANDROID_HOME  sdk with build-tools;36.0.0 and platforms;android-36
#   NDK           ndk r27c (or newer) root
#   LLAMA_DIR     unpacked llama.cpp release "bin-android-arm64" (plain build), with lib/ and include/
#   LLAMA_HEX_DIR unpacked llama.cpp release "bin-android-arm64-snapdragon" (hexagon libs)
#   VERSION       versionName, e.g. 0.1.7
#   VERSION_CODE  integer, must increase
#   KEYSTORE / KS_PASS / KS_ALIAS  release key (never commit it)
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
START=$(date +%s)
OUT="${OUT:-/tmp/ibsari-build}"
BT="$ANDROID_HOME/build-tools/36.0.0"
AJ="$ANDROID_HOME/platforms/android-36/android.jar"
LIBDIR="$LLAMA_DIR/lib"; [ -d "$LIBDIR" ] || LIBDIR="$LLAMA_DIR"
LIBDIR_HEX="$LLAMA_HEX_DIR/lib"; [ -d "$LIBDIR_HEX" ] || LIBDIR_HEX="$LLAMA_HEX_DIR"
INC="${LLAMA_INCLUDE:-$LLAMA_HEX_DIR/include}"
[ -d "$INC" ] || INC="$LLAMA_DIR/include"
CXX="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android24-clang++"
NM="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-nm"
READELF="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf"

mkdir -p "$OUT"/{classes,dex,stage/lib/arm64-v8a,dist}

echo "== 1. JNI wrapper (arm64, 16 KB pages) =="
"$CXX" -shared -fPIC -O2 -std=c++17 -static-libstdc++ -Wno-deprecated-declarations \
  -Wl,-z,max-page-size=16384 \
  -I"$INC" "$HERE/app/jni/ibsari_jni.cpp" \
  -o "$OUT/stage/lib/arm64-v8a/libibsari.so" \
  -L"$LIBDIR" -lllama -lmtmd -llog -ldl

SO="$OUT/stage/lib/arm64-v8a/libibsari.so"

# CHECK 1 - the .so was produced by this run, not left over from an earlier build.
# 0.1.6 shipped the 0.1.5 .so because packaging reused a stale file. This rejects that.
SO_MTIME=$(stat -c %Y "$SO")
if [ "$SO_MTIME" -lt "$START" ]; then
  echo "FATAL: $SO was not written by this build (mtime $SO_MTIME < start $START)." >&2
  echo "Refusing to package a native library that this run did not compile." >&2
  exit 1
fi

# CHECK 2 - no source file in app/ is newer than the compiled .so.
NEWER=$(find "$HERE/app" -type f -newer "$SO" | head -5)
if [ -n "$NEWER" ]; then
  echo "FATAL: these sources are newer than the compiled .so:" >&2
  echo "$NEWER" >&2
  exit 1
fi

EXPORTS=$("$NM" -D --defined-only "$SO" | grep -c 'Java_com_hasanbelal_ibsari')
if [ "$EXPORTS" -ne 9 ]; then
  echo "FATAL: libibsari.so exports $EXPORTS JNI symbols, expected 9." >&2
  echo "This exact check would have caught the 0.1.0 bug (a stale .so without nativeInitStats)." >&2
  exit 1
fi

# CHECK 3 - the loader the app depends on is really linked in. 0.1.6 shipped without it.
# (captured, not piped: grep -q closing the pipe early trips pipefail)
UNDEF=$("$NM" -D --undefined-only "$SO")
case "$UNDEF" in
  *ggml_backend_load_all_from_path*) : ;;
  *)
  echo "FATAL: libibsari.so does not reference ggml_backend_load_all_from_path." >&2
     echo "Without it the app falls back to the default scan, which fails inside an app process (devs=0)." >&2
     exit 1 ;;
esac
echo "native checks: fresh build, sources older than .so, 9 JNI exports, loader symbol present"

echo "== 2. Java -> dex =="
javac -encoding UTF-8 -source 8 -target 8 -nowarn -classpath "$AJ" -d "$OUT/classes" \
  "$HERE"/app/src/com/hasanbelal/ibsari/*.java
"$BT/d8" --lib "$AJ" --min-api 24 --output "$OUT/dex" "$OUT"/classes/com/hasanbelal/ibsari/*.class

echo "== 3. native libs =="
cp "$LIBDIR"/libllama.so "$LIBDIR"/libmtmd.so "$LIBDIR"/libggml.so "$LIBDIR"/libggml-base.so \
   "$LIBDIR"/libggml-cpu-android_*.so "$OUT/stage/lib/arm64-v8a/"
cp "$LIBDIR_HEX"/libggml-hexagon.so "$LIBDIR_HEX"/libggml-htp-v73.so \
   "$LIBDIR_HEX"/libggml-htp-v75.so "$LIBDIR_HEX"/libggml-htp-v79.so \
   "$OUT/stage/lib/arm64-v8a/"
cp "$OUT/dex/classes.dex" "$OUT/stage/"

echo "== 4. package (no model inside: it is downloaded on first run) =="
"$BT/aapt2" link -o "$OUT/base.apk" -I "$AJ" --manifest "$HERE/app/AndroidManifest.xml" \
  --min-sdk-version 24 --target-sdk-version 36 \
  --version-code "$VERSION_CODE" --version-name "$VERSION"
(cd "$OUT/stage" && zip -q ../base.apk classes.dex && zip -q -r ../base.apk lib)
"$BT/zipalign" -f -P 16 4 "$OUT/base.apk" "$OUT/aligned.apk"
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass "pass:$KS_PASS" --ks-key-alias "$KS_ALIAS" \
  --key-pass "pass:$KS_PASS" --out "$OUT/dist/Ibsari-$VERSION.apk" "$OUT/aligned.apk"

echo "== 5. verify =="
"$BT/apksigner" verify --print-certs "$OUT/dist/Ibsari-$VERSION.apk" | grep -E 'DN|SHA-256'
"$BT/zipalign" -c -P 16 4 "$OUT/dist/Ibsari-$VERSION.apk" && echo "16 KB alignment OK"
"$BT/aapt2" dump badging "$OUT/dist/Ibsari-$VERSION.apk" > "$OUT/badging.txt"
sed -n '1,2p' "$OUT/badging.txt"
rm -rf "$OUT/chk" && mkdir -p "$OUT/chk"
unzip -o -q "$OUT/dist/Ibsari-$VERSION.apk" lib/arm64-v8a/libibsari.so classes.dex -d "$OUT/chk"
cmp "$OUT/chk/lib/arm64-v8a/libibsari.so" "$OUT/stage/lib/arm64-v8a/libibsari.so" \
  && echo "packaged .so is byte-identical to the fresh build" \
  || { echo "FATAL: packaged .so differs from the fresh build." >&2; exit 1; }

# CHECK 4 - every DT_NEEDED resolves inside the APK or is a system library.
python3 - "$OUT/stage/lib/arm64-v8a" "$READELF" <<'PYEOF'
import os, subprocess, sys, glob
base, readelf = sys.argv[1], sys.argv[2]
present = {os.path.basename(p) for p in glob.glob(base + "/*.so")}
system = {"libc.so","libm.so","libdl.so","liblog.so","libstdc++.so","libandroid.so",
          "libz.so","libGLESv2.so","libjnigraphics.so","libc++_shared.so","libOpenSLES.so"}
# Hexagon DSP-side libraries resolve libgcc.so on the DSP, through ADSP_LIBRARY_PATH.
dsp = {"libggml-htp-v73.so","libggml-htp-v75.so","libggml-htp-v79.so"}
bad = []
for p in sorted(glob.glob(base + "/*.so")):
    name = os.path.basename(p)
    out = subprocess.run([readelf, "-d", p], capture_output=True, text=True).stdout
    for line in out.splitlines():
        if "NEEDED" in line:
            lib = line.split("[")[1].rstrip("]")
            if lib in present or lib in system:
                continue
            if name in dsp and lib == "libgcc.so":
                continue
            bad.append((name, lib))
if bad:
    print("FATAL: unresolved DT_NEEDED:", bad, file=sys.stderr)
    sys.exit(1)
print("DT_NEEDED check: every dependency resolves inside the APK or is a system library")
PYEOF
ls -l "$OUT/dist/Ibsari-$VERSION.apk"
md5sum "$OUT/dist/Ibsari-$VERSION.apk"
sha256sum "$OUT/dist/Ibsari-$VERSION.apk"
