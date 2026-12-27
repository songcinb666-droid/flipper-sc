# 源码归档

本目录保存 flipper sc 1.7 的 Android 应用源码，以及对应固件源码树。固件升级包、解开的资源和已经编译好的工具文件仍在原来的 `firmware/` 和 `工具/` 目录中，这次没有改那些二进制文件。

## 目录

| 路径 | 来源 |
| --- | --- |
| `source/android-app/` | flipper sc 1.7 的 Android / 应用源码 |
| `source/firmware-official-1.5.1/` | 官方 Flipper Zero 固件 1.5.1 源码 |
| `source/firmware-chinese-momentum-cn-v1.1.6/` | 中文固件 Momentum Firmware CN v1.1.6 源码 |
| `source/firmware-songci1.0/` | songci1.0 固件源码 |

## Android 应用源码

`source/android-app/` 来自私有 Origin 提交 `8a4abd0d5bd586110c08967f2ff5d3a3f51cafc0`，分支 `cursor/flipper-sc-settings-f96e`。导出包解开后共 308 个文件，内部目录保持原样：`android/`、`native/`、`vendor/`、`scripts/`、`tools/`、`firmware/`，以及 `LICENSE`、`README.md`、`NOTES.zh.md`、`.gitignore`。

这次应用源码导出没有包含 `evidence/` 目录，因此证据截图不在 `source/android-app/` 里。仓库原有的 `docs/images/` 没有改动。

## 官方固件源码

`source/firmware-official-1.5.1/` 来自公开仓库：

```bash
git clone --depth 1 --branch 1.5.1 --recursive https://github.com/flipperdevices/flipperzero-firmware.git
```

对应提交是 `9e810dc399e027e48ce07751df72168abbb19065`。克隆后去掉了全部 `.git` 目录和 `.git` 文件，包括子模块里的 `.git`，因此这里保存的是文件本身，不是子模块指针。符号链接仍按符号链接保存。

## 中文固件源码

`source/firmware-chinese-momentum-cn-v1.1.6/` 来自公开仓库：

```bash
git clone --depth 1 --branch v1.1.6 --recursive https://github.com/kalicyh/Momentum-Firmware-CN.git
```

对应提交是 `28b4580a850a6aadea44ce2e5286e0214af75d08`。同样去掉了全部 `.git` 目录和 `.git` 文件，并保留符号链接。

该仓库的 `applications/external` 子模块指向 `kalicyh/Momentum-Apps`。其中包含 WiFi 攻击、解除认证、邪恶门户、BLE 垃圾广播、NFC 密钥破解等外部应用源码。这些源码没有放进本目录。已经编译好的中文固件工具文件仍归档在 `工具/中文固件/` 和 `firmware/chinese-momentum-cn-v1.1.6/`。

## songci1.0 源码

`source/firmware-songci1.0/` 是上述中文固件 v1.1.6 工作树在去掉 `.git` 之后的副本，再覆盖 `source/android-app/firmware/songci/src/` 里保存的修改文件：

| 保存的文件 | 覆盖到 |
| --- | --- |
| `flipper.c` | `furi/flipper.c` |
| `songci_boot_text.h` | `furi/songci_boot_text.h` |
| `main_application.fam` | `applications/main/application.fam` |
| `firmware.scons` | `firmware.scons` |
| `version.py` | `scripts/version.py` |
| `nfc_scene_start.c` | `applications/main/nfc/scenes/nfc_scene_start.c` |
| `nfc_scene_extra_actions.c` | `applications/main/nfc/scenes/nfc_scene_extra_actions.c` |
| `nfc_mf_classic.c` | `applications/main/nfc/helpers/protocol_support/mf_classic/mf_classic.c` |
| `nfc_mf_ultralight.c` | `applications/main/nfc/helpers/protocol_support/mf_ultralight/mf_ultralight.c` |
| `nfc_protocol_support.c` | `applications/main/nfc/helpers/protocol_support/nfc_protocol_support.c` |

构建 songci1.0 时使用了 `SONGCI_FIRMWARE=1`。

重新编译 Phone FAP 时，构建过程会把手机工具源码复制到 `applications_user/`。因此这里也放入了：

- `source/android-app/tools/phone_wifi`
- `source/android-app/tools/phone_net`
- `source/android-app/tools/phone_bt`
- `source/android-app/tools/phone_gps`
- `source/android-app/tools/phone_music`
- `source/android-app/tools/phone_usb`

songci1.0 固件包没有加入攻击工具，已经上传的固件二进制也没有改动。

## 已经归档的固件本体和工具文件

固件本体和编译后的工具文件此前已经放在：

- `firmware/official-1.5.1/`，包括 `firmware.tgz` 和升级包中的 `firmware.dfu`
- `firmware/chinese-momentum-cn-v1.1.6/`，包括 `firmware-cn.tgz` 和升级包中的 `firmware.dfu`
- `firmware/songci1.0/`，包括 `firmware-songci.tgz` 和升级包中的 `firmware.dfu`
- `工具/官方固件/`
- `工具/中文固件/`
- `firmware/songci1.0/工具/`

这些目录这次保持原样。
