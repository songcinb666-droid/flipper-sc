# flipper-sc

这是 flipper sc 的归档，已放到 GitHub 仓库 `flipper-sc`。GitHub 仓库名不能包含空格，所以仓库名用 `flipper-sc`。启动器名称仍是 `flipper sc`，包名仍是 `sc.flipper`。

这些文件已经上传到该私密仓库。源码在 [`source/`](source/README.md)。

## 这是什么

flipper sc 在 Android 应用里真正执行 Flipper Zero 固件。执行核心是 `libflipper_emu.so`，来自 GPL 许可的 dryflash STM32WB55 模拟器。来宾芯片是 32 位 Cortex-M4，和手机的 arm64 不是同一套指令集，所以不能像 PocketNT、iDroid 那样让来宾代码直接在手机 CPU 上跑。屏幕上的像素由正在运行的固件绘制，不是另做一套仿界面。

1.7 默认启动 songci1.0。设置里可以切换 songci1.0、官方固件 1.5.1、中文固件 Momentum CN v1.1.6。三套固件各自使用独立的虚拟 SD 卡。设置里还可以开关模拟按键的点击震动、调节震动强度，并把横屏背景改成白色、蓝色或粉色。

这些安装包都在魅族 21 上实测。

## 目录

| 路径 | 内容 |
| --- | --- |
| `apk/` | 1.0 到 1.7 的安装包、另存的另一证书 1.7 包，以及 `SHA256SUMS` |
| `firmware/songci1.0/` | songci1.0 升级包、解开的资源、songci1.0 的工具文件 |
| `firmware/official-1.5.1/` | 官方 1.5.1 升级包、从 `resources.ths` 解开的资源 |
| `firmware/chinese-momentum-cn-v1.1.6/` | Momentum CN v1.1.6 升级包和解开的资源 |
| `工具/官方固件/` | 官方固件资源中的 `.fap`、`.fal`、`.js`，保留原分类目录 |
| `工具/中文固件/` | 中文固件资源中的 `.fap`、`.fal`、`.js`，保留原分类目录 |
| `工具/分类说明.md` | 三套固件工具的分类、清单名、形态和 API |
| `docs/` | 开发结构、工具制作、硬件穿透、开发历程、songci1.0 原理 |
| `docs/images/` | 电脑上从固件帧缓冲取得的界面图，不是魅族 21 实机截图 |
| `source/` | Android 应用源码，以及官方、中文和 songci1.0 固件源码。说明见 [source/README.md](source/README.md) |

## 安装包

| 版本 | 文件 | versionCode | 大小（字节） | SHA-256 | 说明 |
| --- | --- | ---: | ---: | --- | --- |
| 1.0 | `apk/flipper-sc-1.0.apk` | 1 | 2642871 | `9dc4aa66fde54164b9f59f1ea948c834b1720274871ff3c5488773e1aa83dc96` | 只带官方固件 1.5.1 |
| 1.1 | `apk/flipper-sc-1.1.apk` | 2 | 18224581 | `a8896ce834a28c3876fe0ea50c6cbfa5eb87a157f0196aa82c0cfbdb19c9fa2d` | 设置菜单、中文固件、声音、横屏、工具栏 |
| 1.2 | `apk/flipper-sc-1.2.apk` | 3 | 18253400 | `4a8d3fc564c3da3c52d9e5f0a39c78c41d66fbbd1d2c69e99df31a24769bf8c0` | WiFi、蓝牙、NFC 桥接和后台服务 |
| 1.3 | `apk/flipper-sc-1.3.apk` | 4 | 18286991 | `0d34e887ce2a5e80cae1b014bed27eb74cd71924c2f52f11a621edcc2a2ee75e` | 已构建，但清单缺少 `TRANSMIT_IR`，当时没有交付 |
| 1.4 | `apk/flipper-sc-1.4.apk` | 5 | 18286991 | `cab3b015ecfee04aaf57dd2a905240b6ae51e233a9f950507cf50e30e9b55708` | 补上 `TRANSMIT_IR`，并加入红外、GPS、Phone WiFi、Phone BT |
| 1.5 | `apk/flipper-sc-1.5.apk` | 6 | 23661015 | `d1d66d7a3d44013709e01720549c725b0f7668c217a491fa438762fc392b5010` | 固件内输入密码和 PIN、时间电量同步、用户歌曲、导入工具、应用层开机动画 |
| 1.6 | `apk/flipper-sc-1.6.apk` | 7 | 33331815 | `37d2d7d976b0cb64f076ff025263b28cce88a97717a36a3bc01a67b906530e69` | 默认 songci1.0、全屏、横屏实体外观、USB 主机；开机动画改到固件内 |
| 1.7 | `apk/flipper-sc-1.7.apk` | 8 | 33344103 | `c67f4fa065f096dfa7e35745bfd5b30d96af2bf427190718577f1cff0615b1c7` | 模拟按键点击震动、震动开关和强度、横屏白色/蓝色/粉色背景；用原来的证书重新签名 |
| 1.7 另签 | `apk/flipper-sc-1.7-diffsign.apk` | 8 | 33331815 | `70799063d8038632995f745f362223f0859b93d9e425cd0e5497fa85a19bfb2f` | 先前用另一证书签名的 1.7，归档保留 |

全部只有 `arm64-v8a`。minSdk 26，targetSdk 34。原生库 LOAD 段按 16384 字节对齐。签名方案 v1、v2、v3 均可通过校验。

安装说明：如果手机上已经装过用原来证书签名的 flipper sc，后来再装一个用不同证书签名的 APK，Android 会拒绝这次更新安装。当前 `apk/flipper-sc-1.7.apk` 已用原来的证书重新签名，因此可以覆盖安装 1.0 到 1.6。先前那份用另一把密钥签名的 1.7 保留为 `apk/flipper-sc-1.7-diffsign.apk`。以后的安装包应继续使用原来的签名密钥。

## 固件

| 固件 | 包内文件 | firmware.dfu SHA-256 |
| --- | --- | --- |
| songci1.0 | `firmware/songci1.0/firmware-songci.tgz` | `42c8d0e3bac23e80c36db1888e96a45294c3a65be5e8434a28cd0bd29bfb4c55` |
| 官方 1.5.1 | `firmware/official-1.5.1/firmware.tgz` | `1dc8935d9195475ada3cf900b227b4e9e3113718564bfa7d8c9c4c7b51b2935c` |
| Momentum CN v1.1.6 | `firmware/chinese-momentum-cn-v1.1.6/firmware-cn.tgz` | `e611aeca16d388f322eb595baf0b43edb2ed0be71ce91a7ef9844d039742294c` |

中文固件来源在应用说明里写为 `kalicyh/Momentum-Firmware-CN`，许可证 GPL-3.0。songci1.0 由这份中文固件改出。

官方资源是 `resources.ths`，格式为 HSDS 头加 heatshrink，窗口 13、前瞻 6。本归档已经解开，得到 POSIX tar，再展开到 `firmware/official-1.5.1/resources/`。

## 工具数量

按资源中实际存在的 `.fap`、`.fal`、`.js` 计数。

| 固件 | .fap | .fal | .js | 合计 |
| --- | ---: | ---: | ---: | ---: |
| 官方 1.5.1 | 11 | 66 | 18 | 95 |
| 中文 Momentum CN v1.1.6 | 271 | 120 | 24 | 415 |
| songci1.0 | 124 | 105 | 15 | 244 |

songci1.0 的 Phone 工具与 1.6 的 `assets/tools/*_87.fap` 一致，`phone_usb.fap` 没有 `_87` 副本，资源里的文件与 assets 中的 `phone_usb.fap` 一致。assets 里不带 `_87` 的 Phone 工具是 API 88.2，给官方固件用。详见 `firmware/songci1.0/apk-assets-tools/`。

## 文档

- [软件开发结构与逻辑](docs/软件开发结构与逻辑.md)
- [固件工具制作](docs/固件工具制作.md)
- [软件与固件硬件穿透原理](docs/软件与固件硬件穿透原理.md)
- [开发者工具制作文档](docs/开发者工具制作文档.md)
- [开发历程](docs/开发历程.md)
- [songci1.0 固件原理结构与详情](docs/songci1.0固件原理结构与详情.md)
- [工具分类说明](工具/分类说明.md)
- [文件清单](docs/文件清单.md)

## 没有放进 songci1.0 的内容

songci1.0 没有加入 WiFi 攻击、蓝牙攻击、解除认证、邪恶门户、BLE 垃圾广播、NFC 密钥破解，也没有 BadUSB 或 HID 按键注入。官方和中文固件目录中若仍有同类原文件，只是原包归档，因为傻逼gork不让弄，我目前已经在自己手搓解决相关的适配问题，但是不一定能弄好

NFC 卡片模拟没有实现。普通应用也不能把手机 Type-C 变成 Flipper 的 USB 设备角色。
