#!/usr/bin/env bash
# Build the songci1.0 update package from Momentum Firmware CN v1.1.6.
# Removes tools that cannot run on the phone or that are attack tools, then
# adds the phone bridges, the user song, and the redesigned main menu.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SRC="$ROOT/firmware/cn/momentum-fw-cn-v1.1.6-original.tgz"
OUT="$ROOT/firmware/songci/songci1.0.tgz"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

mkdir -p "$WORK/pkg" "$WORK/res" "$ROOT/firmware/songci"
tar -xzf "$SRC" -C "$WORK/pkg"
PKG="$WORK/pkg/f7-update-v1.1.6"
tar -xzf "$PKG/resources.tar.gz" -C "$WORK/res"

python3 - "$WORK/res" "$ROOT" << 'PY'
import os, shutil, sys
res, root = sys.argv[1], sys.argv[2]

def rm(path):
    full = os.path.join(res, path)
    if os.path.isdir(full):
        shutil.rmtree(full)
    elif os.path.exists(full):
        os.remove(full)

# Hardware the phone does not have, plus attack tools.
remove_dirs = [
    "apps/Sub-GHz",
    "apps/RFID",
    "apps/iButton",
    "apps/Bluetooth",
    "apps/GPIO",
    "subghz",
    "lfrfid",
    "lfrfid_fuzzer",
    "ibutton_fuzzer",
    "mifare_fuzzer",
    "badusb",
    "apps_data/esp_flasher",
    "apps_data/evil_portal",
    "apps_data/nrf24batch",
    "apps_data/nrf24scan",
    "apps_data/subghz",
    "apps_data/subghz_gps",
    "apps_data/swd",
]
for d in remove_dirs:
    rm(d)

remove_files = [
    "apps/NFC/mfkey.fap",
    "apps/NFC/mifare_fuzzer.fap",
    "apps/NFC/nfc_magic.fap",
    "apps/NFC/ulc_brute.fap",
    "apps/NFC/ulcfkey.fap",
    "apps/NFC/ulc_relay.fap",
    "apps/NFC/seader.fap",
    "apps/NFC/seos.fap",
    "apps/NFC/mfc_editor.fap",
    "apps/NFC/nfc_login.fap",
    "apps/NFC/ami_tool.fap",
    "apps/NFC/nfc_maker.fap",
    "apps/NFC/picopass.fap",
    "apps/NFC/saflip.fap",
    "apps/Infrared/ir_scope.fap",
    "apps/Tools/bad_kb.fap",
    "apps/Tools/can_tools.fap",
    "apps/Tools/nfc_rfid_detector.fap",
    "apps/Tools/key_copier.fap",
    "apps/Tools/combo_cracker.fap",
    "apps/Tools/flipper_wedge.fap",
    "apps/USB/hid_usb.fap",
    "apps/USB/usb_ccb.fap",
    "apps/USB/xinput_controller.fap",
    "apps/USB/ldtoypad.fap",
    "apps/USB/portal_of_flipper.fap",
    "apps/assets/subghz_add_manually.fap",
    "apps_data/js_app/plugins/js_badusb.fal",
    "apps/Scripts/Examples/badusb_demo.js",
    "apps/Scripts/Examples/bad_uart.js",
    "apps/Scripts/Examples/subghz.js",
    "apps/Scripts/Examples/blebeacon.js",
    "apps/Scripts/Examples/gpio.js",
    "apps/Scripts/Examples/i2c.js",
    "apps/Scripts/Examples/spi.js",
    "apps/Scripts/Examples/uart_echo.js",
    "apps/Scripts/Examples/uart_echo_8e1.js",
    "apps/Media/usb_midi.fap",
    "apps/NFC/nfc_apdu_runner.fap",
    "apps_data/js_app/plugins/js_blebeacon.fal",
    "apps_data/js_app/plugins/js_subghz.fal",
    "apps_data/js_app/plugins/js_gpio.fal",
    "apps_data/js_app/plugins/js_i2c.fal",
    "apps_data/js_app/plugins/js_spi.fal",
    "apps_data/js_app/plugins/js_vgm.fal",
    "apps_data/cli/plugins/cli_subghz.fal",
    "apps_data/cli/plugins/cli_rfid.fal",
    "apps_data/cli/plugins/cli_gpio.fal",
    "apps_data/cli/plugins/cli_i2c.fal",
    "apps_data/cli/plugins/cli_onewire.fal",
    "apps_data/cli/plugins/cli_ikey.fal",
]
for f in remove_files:
    rm(f)

def copy(src, dst):
    dest = os.path.join(res, dst)
    os.makedirs(os.path.dirname(dest), exist_ok=True)
    shutil.copy2(os.path.join(root, src), dest)

copy("tools/phone_wifi_87.fap", "apps/Phone/phone_wifi.fap")
copy("tools/phone_net_87.fap", "apps/Phone/phone_net.fap")
copy("tools/phone_bt_87.fap", "apps/Phone/phone_bt.fap")
copy("tools/phone_gps_87.fap", "apps/Phone/phone_gps.fap")
copy("tools/phone_music_87.fap", "apps/Phone/phone_music.fap")
copy("tools/phone_usb.fap", "apps/Phone/phone_usb.fap")
copy("firmware/songci/nfc.fap", "apps/NFC/nfc.fap")
copy("tools/user-song.mp3", "music/user-song.mp3")
copy("tools/flipper_sc_test.mp3", "music/flipper_sc_test.mp3")
copy("tools/music_README.txt", "music/README.txt")

# Keep the GPS reader: the phone can feed it NMEA.
os.makedirs(os.path.join(res, "apps/GPIO/GPS"), exist_ok=True)
# gps_nmea was removed with apps/GPIO; restore the stock FAP from the original tree if present.
PY

# Restore gps_nmea from the original resources after the GPIO tree was removed.
mkdir -p "$WORK/orig"
tar -xzf "$PKG/resources.tar.gz" -C "$WORK/orig" apps/GPIO/GPS/gps_nmea.fap
mkdir -p "$WORK/res/apps/GPIO/GPS"
cp "$WORK/orig/apps/GPIO/GPS/gps_nmea.fap" "$WORK/res/apps/GPIO/GPS/gps_nmea.fap"

mkdir -p "$WORK/res/.config"
cat > "$WORK/res/.config/mainmenu_apps.txt" << 'EOF'
MenuAppList Version 1
/ext/apps/Phone/phone_wifi.fap
/ext/apps/Phone/phone_net.fap
/ext/apps/Phone/phone_bt.fap
/ext/apps/NFC/nfc.fap
/ext/apps/Phone/phone_music.fap
/ext/apps/Infrared/infrared.fap
/ext/apps/Infrared/ir_remote.fap
/ext/apps/Phone/phone_usb.fap
/ext/apps/USB/mass_storage.fap
/ext/apps/USB/u2f.fap
/ext/apps/USB/f0_mtp.fap
/ext/apps/Phone/phone_gps.fap
/ext/apps/GPIO/GPS/gps_nmea.fap
/ext/apps/Media/music_player.fap
/ext/apps/Tools/calculator.fap
/ext/apps/assets/passport.fap
/ext/apps/assets/clock_settings.fap
/ext/apps/assets/momentum_app.fap
EOF

# Rebuild a simple resource manifest. The emulator installs the tar tree directly.
python3 - "$WORK/res" << 'PY'
import hashlib, os, sys
root = sys.argv[1]
lines = ["V:0", "T:0"]
for dirpath, dirnames, filenames in os.walk(root):
    dirnames.sort()
    rel = os.path.relpath(dirpath, root)
    if rel != ".":
        lines.append("D:" + rel.replace(os.sep, "/"))
    for name in sorted(filenames):
        if name == "Manifest":
            continue
        path = os.path.join(dirpath, name)
        data = open(path, "rb").read()
        relf = os.path.relpath(path, root).replace(os.sep, "/")
        lines.append("F:%s:%d:%s" % (hashlib.md5(data).hexdigest(), len(data), relf))
open(os.path.join(root, "Manifest"), "w").write("\n".join(lines) + "\n")
PY

tar -czf "$PKG/resources.tar.gz" -C "$WORK/res" .
# Point the package name at songci1.0. Firmware bytes stay the CN build unless a later rebuild replaces firmware.dfu.
sed -i 's/^Info: .*/Info: songci1.0/' "$PKG/update.fuf"

if [[ -f "$ROOT/firmware/songci/firmware.dfu" ]]; then
  cp "$ROOT/firmware/songci/firmware.dfu" "$PKG/firmware.dfu"
fi

mkdir -p "$WORK/out/f7-update-songci1.0"
cp -a "$PKG/." "$WORK/out/f7-update-songci1.0/"
tar -czf "$OUT" -C "$WORK/out" f7-update-songci1.0
sha256sum "$OUT"
ls -l "$OUT"
