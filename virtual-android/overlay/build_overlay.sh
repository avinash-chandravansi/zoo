#!/bin/bash
# Builds app/src/main/assets/overlay.zip: files laid over the guest ROM after
# it is unpacked. Contents: Google Play services + Services Framework (from
# Open GApps pico, Android 8.1 arm64) and the FixedLocation system app.
#
# Needs: ANDROID_HOME, VA_KEYSTORE_PATH, VA_KEYSTORE_PASSWORD, curl, unzip, xz, zip.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(dirname "$here")"
work="${OVERLAY_WORK:-$root/build/overlay}"
bt="$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)"
platform="$(ls -d "$ANDROID_HOME"/platforms/android-* | sort -V | tail -1)"
gapps_url="https://downloads.sourceforge.net/project/opengapps/arm64/20220215/open_gapps-arm64-8.1-pico-20220215.zip"

rm -rf "$work/stage" "$work/fl" "$work/gx"
mkdir -p "$work/stage/rootfs/system" "$work/fl/classes" "$work/gx"
sys="$work/stage/rootfs/system"

# --- Google Play services ---
[ -f "$work/gapps.zip" ] || curl -fL --retry 3 -o "$work/gapps.zip" "$gapps_url"
for part in gmscore-arm64 gsfcore-all defaultetc-common defaultframework-common; do
    unzip -q -o "$work/gapps.zip" "Core/$part.tar.lz" -d "$work/gx"
    xz --format=lzip -dc "$work/gx/Core/$part.tar.lz" | tar -x -C "$work/gx"
done
mkdir -p "$sys/priv-app" "$sys/etc/permissions" "$sys/etc/sysconfig" \
         "$sys/etc/default-permissions" "$sys/framework"
cp -r "$work/gx/gmscore-arm64/nodpi/priv-app/PrebuiltGmsCorePix" "$sys/priv-app/"
cp -r "$work/gx/gsfcore-all/nodpi/priv-app/GoogleServicesFramework" "$sys/priv-app/"
cp "$work/gx/defaultetc-common/common/etc/permissions/"*.xml "$sys/etc/permissions/"
cp "$work/gx/defaultetc-common/common/etc/sysconfig/google.xml" "$sys/etc/sysconfig/"
cp "$work/gx/defaultetc-common/common/etc/default-permissions/"*.xml "$sys/etc/default-permissions/"
cp "$work/gx/defaultframework-common/common/etc/permissions/"*.xml "$sys/etc/permissions/"
cp "$work/gx/defaultframework-common/common/framework/"*.jar "$sys/framework/"

# --- FixedLocation system app ---
fl="$root/fixedlocation"
javac -source 8 -target 8 -Xlint:-options -cp "$platform/android.jar" \
    -d "$work/fl/classes" $(find "$fl/src" -name '*.java')
"$bt/d8" --lib "$platform/android.jar" --min-api 27 --output "$work/fl" \
    $(find "$work/fl/classes" -name '*.class')
"$bt/aapt2" link -o "$work/fl/unsigned.apk" -I "$platform/android.jar" \
    --manifest "$fl/AndroidManifest.xml"
(cd "$work/fl" && zip -q unsigned.apk classes.dex)
"$bt/zipalign" -f 4 "$work/fl/unsigned.apk" "$work/fl/aligned.apk"
mkdir -p "$sys/priv-app/FixedLocation"
"$bt/apksigner" sign --ks "$VA_KEYSTORE_PATH" --ks-type PKCS12 \
    --ks-pass "pass:$VA_KEYSTORE_PASSWORD" --ks-key-alias twoyi \
    --out "$sys/priv-app/FixedLocation/FixedLocation.apk" "$work/fl/aligned.apk"
rm -f "$sys/priv-app/FixedLocation/"*.idsig
cp "$here/privapp-permissions-fixedlocation.xml" "$sys/etc/permissions/"

# --- pack (stored: the APKs inside are already compressed) ---
mkdir -p "$root/app/src/main/assets"
rm -f "$root/app/src/main/assets/overlay.zip"
(cd "$work/stage" && zip -q -0 -r "$root/app/src/main/assets/overlay.zip" rootfs)
unzip -l "$root/app/src/main/assets/overlay.zip"
