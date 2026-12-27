# Building the APK

Based on the open-source twoyi container (MPL-2.0), with the modern-toolchain
and touch-input changes from the Jfdedit3/twoyi fork (commit 13922ff).
Guest: twoyi's prebuilt Android 8.1 arm64 ROM, rooted with Superuser.

Requirements: JDK 17+, Gradle 8.13+, Android SDK platform 36, NDK 28.2.13676358,
Rust with the `aarch64-linux-android` target, `cargo install cargo-xdk --version 2.12.6 --locked`.

1. The ROM is not stored in git (about 200 MB). Take `assets/rootfs.7z` and
   `assets/rom.ini` out of the official release APK
   `https://github.com/twoyi/twoyi/releases/download/0.5.4/twoyi_0.5.4-03211927-release.apk`
   and put both in `app/src/main/assets/`.
2. Create `local.properties` with `sdk.dir=<your SDK path>` and set
   `ANDROID_NDK_HOME` to the NDK path.
3. Signing: set `VA_KEYSTORE_PATH` (PKCS12, key alias `twoyi`) and
   `VA_KEYSTORE_PASSWORD`. Keep the keystore; a different key means the app
   must be uninstalled (losing the virtual phone's data) before updating.
4. `gradle assembleRelease` → `app/build/outputs/apk/release/app-release.apk`
