#!/bin/bash
# Builds app/src/main/assets/overlay.zip: files laid over the guest ROM after
# it is unpacked, plus a matching assets/rom.ini.
#
# Contents:
#   - Google Play services, Services Framework and Play Store (Open GApps pico,
#     Android 8.1 arm64)
#   - FixedLocation system app (fixedlocation/)
#   - stand-in camera service (fakecam/) and a simple Camera app (guestcamera/)
#
# Needs: ANDROID_HOME (platform 27, build-tools, an NDK), VA_KEYSTORE_PATH,
# VA_KEYSTORE_PASSWORD, curl, unzip, xz, zip.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(dirname "$here")"
work="${OVERLAY_WORK:-$root/build/overlay}"
bt="$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)"
platform="$ANDROID_HOME/platforms/android-27"
ndk="${ANDROID_NDK_HOME:-$(ls -d "$ANDROID_HOME"/ndk/* | sort -V | tail -1)}"
clang="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android27-clang"
gapps_url="https://downloads.sourceforge.net/project/opengapps/arm64/20220215/open_gapps-arm64-8.1-pico-20220215.zip"

rm -rf "$work/stage" "$work/apk" "$work/gx" "$work/fakecam"
mkdir -p "$work/stage/rootfs/system" "$work/gx"
sys="$work/stage/rootfs/system"
mkdir -p "$sys/priv-app" "$sys/app" "$sys/etc/permissions" "$sys/etc/sysconfig" \
         "$sys/etc/default-permissions" "$sys/etc/init" "$sys/framework" "$sys/lib64"

# --- Google apps ---
[ -f "$work/gapps.zip" ] || curl -fL --retry 3 -o "$work/gapps.zip" "$gapps_url"
for part in gmscore-arm64 gsfcore-all vending-arm64 defaultetc-common defaultframework-common; do
    unzip -q -o "$work/gapps.zip" "Core/$part.tar.lz" -d "$work/gx"
    xz --format=lzip -dc "$work/gx/Core/$part.tar.lz" | tar -x -C "$work/gx"
done
cp -r "$work/gx/gmscore-arm64/nodpi/priv-app/PrebuiltGmsCorePix" "$sys/priv-app/"
cp -r "$work/gx/gsfcore-all/nodpi/priv-app/GoogleServicesFramework" "$sys/priv-app/"
cp -r "$work/gx/vending-arm64/nodpi/priv-app/Phonesky" "$sys/priv-app/"
cp "$work/gx/defaultetc-common/common/etc/permissions/"*.xml "$sys/etc/permissions/"
cp "$work/gx/defaultetc-common/common/etc/sysconfig/google.xml" "$sys/etc/sysconfig/"
cp "$work/gx/defaultetc-common/common/etc/default-permissions/"*.xml "$sys/etc/default-permissions/"
cp "$work/gx/defaultframework-common/common/etc/permissions/"*.xml "$sys/etc/permissions/"
cp "$work/gx/defaultframework-common/common/framework/"*.jar "$sys/framework/"

# build_dex <source dir> <output dir>: compiles Java sources to classes.dex
build_dex() {
    mkdir -p "$2/classes"
    javac -source 8 -target 8 -Xlint:-options -cp "$platform/android.jar" \
        -d "$2/classes" $(find "$1/src" -name '*.java')
    "$bt/d8" --lib "$platform/android.jar" --min-api 21 --output "$2" \
        $(find "$2/classes" -name '*.class')
}

# build_apk <source dir> <output apk>: manifest-only resources, signed
build_apk() {
    local out="$work/apk/$(basename "$1")"
    build_dex "$1" "$out"
    "$bt/aapt2" link -o "$out/unsigned.apk" -I "$platform/android.jar" \
        --manifest "$1/AndroidManifest.xml"
    (cd "$out" && zip -q unsigned.apk classes.dex)
    "$bt/zipalign" -f 4 "$out/unsigned.apk" "$out/aligned.apk"
    mkdir -p "$(dirname "$2")"
    "$bt/apksigner" sign --ks "$VA_KEYSTORE_PATH" --ks-type PKCS12 \
        --ks-pass "pass:$VA_KEYSTORE_PASSWORD" --ks-key-alias twoyi \
        --min-sdk-version 21 --out "$2" "$out/aligned.apk"
    rm -f "$2.idsig"
}

# --- FixedLocation system app ---
build_apk "$root/fixedlocation" "$sys/priv-app/FixedLocation/FixedLocation.apk"
cp "$here/privapp-permissions-fixedlocation.xml" "$sys/etc/permissions/"

# --- camera: stand-in service (jar + native library), start rule, feature file, Camera app ---
build_dex "$root/fakecam" "$work/fakecam"
(cd "$work/fakecam" && zip -q fakecam.jar classes.dex)
cp "$work/fakecam/fakecam.jar" "$sys/framework/fakecam.jar"
"$clang" -shared -fPIC -O2 -Wall -Wextra -o "$sys/lib64/libfakecam_jni.so" \
    "$root/fakecam/jni/fakecam_jni.c" -landroid -llog -lnativewindow
cp "$here/fakecamera.rc" "$sys/etc/init/"
cp "$here/android.hardware.camera.xml" "$sys/etc/permissions/"
build_apk "$root/guestcamera" "$sys/app/GuestCamera/GuestCamera.apk"

# --- ROM version: a newer code than the installed one makes the app unpack
# the ROM and this overlay again on its next start (user data is kept). ---
code="$(date -u +%Y%m%d%H%M%S)"
printf 'author=weishu\ncode=%s\nversion=1.0.0-%s\nmd5=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\n' "$code" "$code" \
    > "$work/stage/rootfs/rom.ini"
mkdir -p "$root/app/src/main/assets"
cp "$work/stage/rootfs/rom.ini" "$root/app/src/main/assets/rom.ini"

# --- pack (stored: the APKs inside are already compressed) ---
rm -f "$root/app/src/main/assets/overlay.zip"
(cd "$work/stage" && zip -q -0 -r "$root/app/src/main/assets/overlay.zip" rootfs)
unzip -l "$root/app/src/main/assets/overlay.zip"
