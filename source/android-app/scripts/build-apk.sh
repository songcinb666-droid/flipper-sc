#!/usr/bin/env bash
# Build an arm64-only, zipaligned, v1+v2+v3 signed flipper sc APK.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ANDROID_HOME="${ANDROID_HOME:-$HOME/android-sdk}"
BUILD_TOOLS="${BUILD_TOOLS:-$ANDROID_HOME/build-tools/35.0.1}"
ANDROID_JAR="${ANDROID_JAR:-$ANDROID_HOME/platforms/android-34/android.jar}"
NDK="${NDK:-$ANDROID_HOME/ndk/27.2.12479018}"
OUT="$ROOT/build"
DIST="$ROOT/dist"
KEYSTORE="$ROOT/keystore/flipper-sc.jks"

export PATH="$BUILD_TOOLS:$PATH"

need() {
  command -v "$1" >/dev/null || { echo "missing $1" >&2; exit 1; }
}
need cargo
need javac
need zip
need unzip
test -x "$BUILD_TOOLS/aapt2"
test -x "$BUILD_TOOLS/d8"
test -x "$BUILD_TOOLS/zipalign"
test -x "$BUILD_TOOLS/apksigner"
test -f "$ANDROID_JAR"
test -x "$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang"

FW="$ROOT/firmware/flipper-z-f7-update-1.5.1.tgz"
FW_CN="$ROOT/firmware/cn/momentum-fw-cn-v1.1.6-original.tgz"
FW_SONGCI="$ROOT/firmware/songci/songci1.0.tgz"
echo "44d0045d0bfb83c359bb7910c639b869856997bdcda62f4276bde0cb0653fa52  $FW" | sha256sum -c -
echo "04c0d36dfaa8cb072545cd2f3bdac57fec0cd6d1a6b64684dfc604b2cdbaf5a7  $FW_CN" | sha256sum -c -
test -f "$FW_SONGCI"
echo "68010bd9a30b97b44890a7ea74058dace1c03d1e656a4a8aa9ab14908462607b  $ROOT/tools/flipjump.fap" | sha256sum -c -
echo "6cfd75084d2974174689984cee33f9000fe9c9d00ec1e31dbfb76942d4cab49b  $ROOT/tools/music_player.fap" | sha256sum -c -
echo "6aec57a46fa97502f98b5cb92f4ec4e7434d895232b26051e3b0298eaaae8038  $ROOT/tools/music_player_87.fap" | sha256sum -c -
echo "f03c44d7075e38c774b5837a3398d18792143e578e67d7b310c6706432d4e996  $ROOT/tools/Amazing_Grace.fmf" | sha256sum -c -
echo "ae2ca924cc0cd50990897b80aa80f942c32a2b083cd6899e65808b5cbca0e8f7  $ROOT/tools/Silent_Night.fmf" | sha256sum -c -
echo "7c6e698ef0e3b7f827165616706353899630fe285bd19c0106ece30b153a1c7e  $ROOT/tools/Haste_to_the_Wedding.fmf" | sha256sum -c -
echo "99322124f51c1b180501c2459f0342110bb1e8696b7105d9fcf5563792737b74  $ROOT/tools/phone_net.fap" | sha256sum -c -
echo "a6c1a17a89e422d51fb56476e29fb4a628990235521ecab3ce5453afe0653fc4  $ROOT/tools/phone_net_87.fap" | sha256sum -c -
echo "1c76c1f3c47faa7cc36eb93abc0ed4881faf072b073a02542dd187922f32c08e  $ROOT/tools/phone_wifi.fap" | sha256sum -c -
echo "41a981c0008b35b0f59df23c292f051d1b874277c8753430074a9ac845274524  $ROOT/tools/phone_wifi_87.fap" | sha256sum -c -
echo "88d2ce8c857c812bc267338e833354ae8bd5b20a4cb43f8038a1cd9bbc138565  $ROOT/tools/phone_bt.fap" | sha256sum -c -
echo "83c1ffa33116132703e3701f2a159ef046751c461c774a4f9d39f7ff26ab49d2  $ROOT/tools/phone_bt_87.fap" | sha256sum -c -
echo "91ac9cb3b02711b76243cf56f47481e42d33e7b1c268d821d7511890fa4d72fa  $ROOT/tools/phone_gps.fap" | sha256sum -c -
echo "b8240947295ce34826102d37b4beb525dccc92d797dd1147124115426a1ce39a  $ROOT/tools/phone_gps_87.fap" | sha256sum -c -
echo "15fa03dd8a4c06fb994ce4be998158fdb236b9d739dbe67e8d727c91ed25ea4e  $ROOT/tools/phone_music.fap" | sha256sum -c -
echo "56daddc381d9e6c4d19a354d91834e1e98d643b083e65bed99f591fea8072248  $ROOT/tools/phone_music_87.fap" | sha256sum -c -
echo "0b438f840a97b8aedd4895c5d09f3f16dbe49e07d0d041717762f69a0f203fad  $ROOT/tools/phone_usb.fap" | sha256sum -c -
echo "df2880dbca73ad0ef5df7fa9aed66e39db7812f031cdf87a8753005b43eb6fc8  $ROOT/tools/flipper_sc_test.mp3" | sha256sum -c -
echo "4e6d330355e253233df6b106c49a67164091bf175f824a4b63232a9b62f888bb  $ROOT/tools/user-song.mp3" | sha256sum -c -

rm -rf "$OUT"
mkdir -p "$OUT/compiled" "$OUT/apk/lib/arm64-v8a" "$OUT/apk/assets/tools" "$OUT/classes" "$DIST" "$ROOT/keystore"

if [[ ! -f "$KEYSTORE" ]]; then
  keytool -genkeypair -keystore "$KEYSTORE" -alias flipper-sc -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass flippersc -keypass flippersc \
    -dname "CN=flipper sc, OU=flipper sc, O=flipper sc, L=Local, ST=Local, C=CN"
fi

PREBUILT="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
mkdir -p "$ROOT/native/.cargo"
cat > "$ROOT/native/.cargo/config.toml" << EOF
[target.aarch64-linux-android]
linker = "$PREBUILT/aarch64-linux-android26-clang"
ar = "$PREBUILT/llvm-ar"
rustflags = ["-C", "link-arg=-Wl,-z,max-page-size=16384", "-C", "link-arg=-Wl,-z,common-page-size=16384"]
EOF

(
  cd "$ROOT/native"
  cargo +1.99.1 build --release --target aarch64-linux-android
)
cp "$ROOT/native/target/aarch64-linux-android/release/libflipper_emu.so" \
  "$OUT/apk/lib/arm64-v8a/libflipper_emu.so"
# Strip debug info but keep the dynamic symbol table JNI needs.
"$PREBUILT/llvm-strip" --strip-unneeded "$OUT/apk/lib/arm64-v8a/libflipper_emu.so"

cp "$FW" "$OUT/apk/assets/firmware.tgz"
cp "$FW_CN" "$OUT/apk/assets/firmware-cn.tgz"
cp "$FW_SONGCI" "$OUT/apk/assets/firmware-songci.tgz"
cp "$ROOT/tools/flipjump.fap" "$OUT/apk/assets/tools/flipjump.fap"
cp "$ROOT/tools/music_player.fap" "$OUT/apk/assets/tools/music_player.fap"
cp "$ROOT/tools/music_player_87.fap" "$OUT/apk/assets/tools/music_player_87.fap"
cp "$ROOT/tools/Amazing_Grace.fmf" "$OUT/apk/assets/tools/Amazing_Grace.fmf"
cp "$ROOT/tools/Silent_Night.fmf" "$OUT/apk/assets/tools/Silent_Night.fmf"
cp "$ROOT/tools/Haste_to_the_Wedding.fmf" "$OUT/apk/assets/tools/Haste_to_the_Wedding.fmf"
cp "$ROOT/tools/phone_net.fap" "$OUT/apk/assets/tools/phone_net.fap"
cp "$ROOT/tools/phone_net_87.fap" "$OUT/apk/assets/tools/phone_net_87.fap"
cp "$ROOT/tools/phone_wifi.fap" "$OUT/apk/assets/tools/phone_wifi.fap"
cp "$ROOT/tools/phone_wifi_87.fap" "$OUT/apk/assets/tools/phone_wifi_87.fap"
cp "$ROOT/tools/phone_bt.fap" "$OUT/apk/assets/tools/phone_bt.fap"
cp "$ROOT/tools/phone_bt_87.fap" "$OUT/apk/assets/tools/phone_bt_87.fap"
cp "$ROOT/tools/phone_gps.fap" "$OUT/apk/assets/tools/phone_gps.fap"
cp "$ROOT/tools/phone_gps_87.fap" "$OUT/apk/assets/tools/phone_gps_87.fap"
cp "$ROOT/tools/phone_music.fap" "$OUT/apk/assets/tools/phone_music.fap"
cp "$ROOT/tools/phone_music_87.fap" "$OUT/apk/assets/tools/phone_music_87.fap"
cp "$ROOT/tools/phone_usb.fap" "$OUT/apk/assets/tools/phone_usb.fap"
cp "$ROOT/tools/flipper_sc_test.mp3" "$OUT/apk/assets/tools/flipper_sc_test.mp3"
cp "$ROOT/tools/user-song.mp3" "$OUT/apk/assets/tools/user-song.mp3"
cp "$ROOT/tools/flipper_sc_test.fmf" "$OUT/apk/assets/tools/flipper_sc_test.fmf"
cp "$ROOT/tools/music_README.txt" "$OUT/apk/assets/tools/music_README.txt"

"$BUILD_TOOLS/aapt2" compile --dir "$ROOT/android/res" -o "$OUT/compiled"
"$BUILD_TOOLS/aapt2" link \
  -o "$OUT/base.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$ROOT/android/AndroidManifest.xml" \
  --min-sdk-version 26 \
  --target-sdk-version 34 \
  --version-code 8 \
  --version-name 1.7 \
  "$OUT/compiled"/*.flat

javac --release 8 -classpath "$ANDROID_JAR" -d "$OUT/classes" \
  "$ROOT/android/src/sc/flipper/Emu.java" \
  "$ROOT/android/src/sc/flipper/Speaker.java" \
  "$ROOT/android/src/sc/flipper/MainActivity.java" \
  "$ROOT/android/src/sc/flipper/RadioBridge.java" \
  "$ROOT/android/src/sc/flipper/EmuService.java"
"$BUILD_TOOLS/d8" --min-api 26 --lib "$ANDROID_JAR" --output "$OUT" $(find "$OUT/classes" -name '*.class')

cp "$OUT/base.apk" "$OUT/unsigned.apk"
(
  cd "$OUT"
  zip -q -X unsigned.apk classes.dex
  cd apk
  zip -q -X -r ../unsigned.apk lib assets
)

"$BUILD_TOOLS/zipalign" -f -P 16 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
"$BUILD_TOOLS/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-key-alias flipper-sc \
  --ks-pass pass:flippersc \
  --key-pass pass:flippersc \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --out "$DIST/flipper-sc.apk" \
  "$OUT/aligned.apk"

"$BUILD_TOOLS/apksigner" verify --verbose --print-certs --min-sdk-version 21 "$DIST/flipper-sc.apk"
"$BUILD_TOOLS/zipalign" -c -P 16 4 "$DIST/flipper-sc.apk"
echo "---- badging ----"
"$BUILD_TOOLS/aapt" dump badging "$DIST/flipper-sc.apk"
ls -l "$DIST/flipper-sc.apk"
sha256sum "$DIST/flipper-sc.apk"
