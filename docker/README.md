# Local Android arm64 build (reusable Docker environment)

The environment is defined by `docker-compose.yml` (YAML) and `Dockerfile.android`.
It reuses the existing `clipcascade/android-builder:local` image (Android SDK / NDK
28.2.13676358 / JDK 17) and adds the same tool versions as the cloud build in
`.github/workflows/buildapp.yml`:

- Rust 1.75 + `aarch64-linux-android` target
- cargo-ndk 3.1.2, cargo-expand 1.0.95, flutter_rust_bridge_codegen 1.80.1
- Flutter 3.24.5
- vcpkg at `9e593bb18ea69cc5095e012465dcd675a822ed0d`
- Go 1.26.11 + sing-box v1.15.0-alpha.16 built from source for
  `GOOS=android/arm64`, with a blank import of tailscale's `feature/androidbin`
  so tailscale can start under an unprivileged Android app UID (no
  `NETLINK_ROUTE` permission needed). The Android fallback is patched to return
  a synthetic interface even when there is no network, so tsnet does not die
  while offline.

All downloads and build caches live in named volumes, so subsequent builds do not
re-download dependencies. `build-apk.sh` is idempotent and reuses them.

| volume | purpose |
| --- | --- |
| `rustdesk-android_cargo-home` | cargo registry / installed cargo tools |
| `rustdesk-android_rustup-home` | Rust 1.75 + aarch64 target |
| `rustdesk-android_cargo-target` | Rust build artifacts |
| `rustdesk-android_pub-cache` | Flutter/Dart packages |
| `rustdesk-android_gradle-cache` | Gradle dependencies and Android SDK packages |
| `rustdesk-android_vcpkg-root` | vcpkg checkout + installed arm64-android ports |
| `rustdesk-android_flutter-sdk` | Flutter 3.24.5 SDK |

## One-time setup

Large downloads are cached on the host under `docker/cache/` (ignored by git):

```bash
mkdir -p docker/cache
wget -c -O docker/cache/flutter_linux_3.24.5-stable.tar.xz \
  https://storage.flutter-io.cn/flutter_infra_release/releases/stable/linux/flutter_linux_3.24.5-stable.tar.xz
wget -O docker/cache/vcpkg-glibc \
  https://github.com/microsoft/vcpkg-tool/releases/download/2026-07-27/vcpkg-glibc

docker compose -f docker/docker-compose.yml build
docker compose -f docker/docker-compose.yml up -d builder
```

## Build the APK

```bash
docker compose -f docker/docker-compose.yml exec -T builder \
  bash /workspace/docker/build-apk.sh
```

`build-apk.sh` copies the rebuilt sing-box binary to
`flutter/android/app/src/main/jniLibs/arm64-v8a/libsing_box.so` before Gradle runs.
Output: `artifacts/rustdesk-local-aarch64.apk` (arm64 APK with `libsing_box.so`).

## Reuse / cleanup

The container `rustdesk-android-builder` is started with `restart: unless-stopped`
and stays running; subsequent builds only redo changed parts. To keep caches but
refresh the image: `docker compose up -d --force-recreate`. To remove all caches:
`docker compose down -v`.
