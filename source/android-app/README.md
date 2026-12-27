# flipper sc

Android app that runs Flipper Zero firmware on an emulated STM32WB55. The launcher name is `flipper sc`. The screen is drawn by the running firmware.

The app starts on songci1.0, a redesigned Momentum Firmware CN build. Its own settings menu can switch among songci1.0, official firmware 1.5.1, and Momentum Firmware CN v1.1.6, install a few redistributable tools onto the virtual SD card, import a user-picked tool file, play firmware speaker tones, lock landscape, hide the system bars, rearrange the on-screen buttons, turn button click vibration on or off, change that vibration strength, and choose a landscape background.

The settings menu can hand the phone Wi-Fi, Bluetooth, NFC reader, IR transmitter, and location to the running firmware. Phone WiFi can select a scanned network and enter its password. Phone BT can pair a scanned device and enter a PIN when pairing asks for one. Android 10 and later still shows a system Wi-Fi confirmation sheet, and the system pairing dialog may still appear. NFC card emulation is not available: Android host-card emulation is ISO-DEP only, and the emulated ST25R3916 has no listen mode.

Version 1.5 also syncs the firmware clock and battery with the phone, keeps the user song `music/user-song.mp3` on the virtual SD card, and plays that MP3 through Phone Music on the phone speaker. The firmware Music Player cannot play MP3.

Version 1.6 draws the songci1.0 boot animation inside the firmware, removes the app overlay animation, and adds Phone USB host access for attached serial devices and mass-storage inquiry. BadUSB and USB HID keystroke tools are not included.

Version 1.7 adds a short click vibration when an on-screen Flipper button is pressed. Settings can turn that click vibration on or off and set its strength to weak, medium, or strong. The default is on at medium strength. Firmware vibro-motor vibration is unchanged. Landscape mode can keep the original dark background or switch to white, blue, or pink. Light backgrounds use darker footer text so the labels stay readable.

## Build

Needs JDK 21, Rust 1.99.1 with the `aarch64-linux-android` target, and an Android SDK with platform 34, build-tools 35.0.1, and NDK 27.

```bash
scripts/build-apk.sh
```

The signed APK is written to `dist/flipper-sc.apk`.

## What was verified

See `NOTES.zh.md` and `evidence/`. Firmware screens, clock, battery, virtual SD files, Phone WiFi password entry, Phone BT PIN entry, and the Phone Music play command were checked by executing the firmware on this computer. The APK was checked with `aapt`, `zipalign`, and `apksigner`. It was not installed on a phone in this environment.

## License

The emulator core is dryflash-FZ, GPL-3.0-or-later. The official firmware is GPL-3.0. The Chinese firmware package is Momentum Firmware CN, GPL-3.0. Bundled tools keep their own licenses, listed in `tools/SOURCES.txt`. This app is distributed under GPL-3.0-or-later.
