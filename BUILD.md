# إبصاري — how the APK is built (no Gradle)

Toolchain: JDK 17 (Adoptium), Android cmdline-tools 9862592, build-tools 36.0.0,
platform android-36, NDK r27c, llama.cpp release b13810
(`llama-b13810-bin-android-arm64.tar.gz` = plain CPU build, no OpenCL/Hexagon deps).

1. Native JNI (arm64):
   $NDK/aarch64-linux-android24-clang++ -shared -fPIC -O2 -std=c++17 -static-libstdc++ \
     -I<snapdragon release>/include jni/ibsari_jni.cpp -o stage/lib/arm64-v8a/libibsari.so \
     -L<release>/lib -lllama -lmtmd -llog
2. Java: javac -encoding UTF-8 -source 8 -target 8 -classpath android.jar -d classes src/...
3. Dex: d8 --lib android.jar --min-api 24 --output dex classes/com/hasanbelal/ibsari/MainActivity*.class
4. Resources+assets: aapt2 link -o base.apk -I android.jar --manifest AndroidManifest.xml \
     -A assets --no-compress --min-sdk-version 24 --target-sdk-version 36
   assets = lfm.gguf (LFM2.5-VL-450M-Q4_0, 219,311,264 B) + mmproj.gguf (Q8_0, 102,815,168 B)
5. zip classes.dex + lib/ into base.apk, zipalign -f -p 4, apksigner sign (keystore ks.jks,
   alias ibsari, store/key pass "ibsari" — kept in the build sandbox only).

Native libs bundled: libllama, libmtmd, libggml, libggml-base,
libggml-cpu-android_{armv8.0_1,armv8.2_1,armv8.2_2,armv8.6_1,armv9.0_1,armv9.2_1,armv9.2_2}, libibsari.

Gotchas found:
- This llama.cpp version needs ggml_backend_load_all() before loading a model, else
  "no backends are loaded". It resolves backends relative to the calling .so, so on Android
  libibsari.so must sit in the same lib dir (it does); a fallback calls
  ggml_backend_load_all_from_path(getApplicationInfo().nativeLibraryDir).
- The prebuilt Android libs are built with NDK r29; NDK r27c links against them fine.
