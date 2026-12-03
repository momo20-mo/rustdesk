#!/usr/bin/env bash
# Build the Android arm64 APK inside the reusable rustdesk-android-builder container.
# Usage: docker compose -f docker/docker-compose.yml exec builder /workspace/docker/build-apk.sh
set -euo pipefail

cd /workspace
log() { echo "[build-apk] $*"; }

# cargo metadata follows git submodules; the Chromium host is unreliable here.
git config --global url."https://github.com/webmproject/libwebm.git".insteadOf \
    "https://chromium.googlesource.com/webm/libwebm"
git config --global http.lowSpeedLimit 0
git config --global http.lowSpeedTime 600

log "tool versions"
flutter --version | head -2
rustc --version
cargo ndk --version
java -version 2>&1 | head -1

if [ ! -d /opt/android/platforms/android-36 ]; then
    log "installing Android platform 36"
    yes | sdkmanager --sdk_root=/opt/android "platforms;android-36" "build-tools;36.0.0" >/dev/null || true
    test -d /opt/android/platforms/android-36
fi

if [ ! -d "$VCPKG_ROOT/installed/arm64-android" ]; then
    log "building vcpkg arm64-android dependencies"
    ./flutter/build_android_deps.sh arm64-v8a
else
    log "vcpkg arm64-android dependencies already cached"
fi

if [ ! -f flutter/lib/generated_bridge.dart ] || [ ! -f src/bridge_generated.rs ]; then
    log "generating flutter_rust_bridge files"
    (cd flutter && flutter pub get)
    flutter_rust_bridge_codegen \
        --rust-input ./src/flutter_ffi.rs \
        --dart-output ./flutter/lib/generated_bridge.dart \
        --c-output /tmp/bridge_generated.h
else
    log "bridge files already present"
fi

log "building Rust library for aarch64-linux-android"
./flutter/ndk_arm64.sh
mkdir -p flutter/android/app/src/main/jniLibs/arm64-v8a
RUST_TARGET_DIR="${CARGO_TARGET_DIR:-/workspace/target}"
cp "$RUST_TARGET_DIR/aarch64-linux-android/release/liblibrustdesk.so" \
   ./flutter/android/app/src/main/jniLibs/arm64-v8a/librustdesk.so
cp "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so" \
   ./flutter/android/app/src/main/jniLibs/arm64-v8a/

log "installing rebuilt sing-box binary"
cp /opt/sing-box-android-arm64 \
    ./flutter/android/app/src/main/jniLibs/arm64-v8a/libsing_box.so

log "building APK"
cp flutter/android/gradle.properties /tmp/gradle.properties.bak
cp flutter/android/app/build.gradle /tmp/app-build.gradle.bak
restore() {
    cp /tmp/gradle.properties.bak flutter/android/gradle.properties
    cp /tmp/app-build.gradle.bak flutter/android/app/build.gradle
}
trap restore EXIT
sed -i "s/org.gradle.jvmargs=-Xmx1024M/org.gradle.jvmargs=-Xmx2g/g" flutter/android/gradle.properties
sed -i "s/signingConfigs.release/signingConfigs.debug/g" flutter/android/app/build.gradle
(cd flutter && flutter build apk --release --target-platform android-arm64 --split-per-abi)

APK=flutter/build/app/outputs/flutter-apk/app-arm64-v8a-release.apk
if [ ! -f "$APK" ]; then
    log "APK not found at $APK"
    exit 1
fi
mkdir -p /workspace/artifacts
cp "$APK" /workspace/artifacts/rustdesk-local-aarch64.apk
log "done: /workspace/artifacts/rustdesk-local-aarch64.apk ($(du -h /workspace/artifacts/rustdesk-local-aarch64.apk | cut -f1))"
