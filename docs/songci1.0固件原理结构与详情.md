# songci1.0 固件原理、结构与详情

## 1. 它是什么

songci1.0 是 flipper sc 1.6 默认启动的固件。应用设置中的说明是：“songci1.0，由 Momentum 中文固件改出的默认固件”。中文固件本身仍是 Momentum Firmware CN v1.1.6，来源标注为 `kalicyh/Momentum-Firmware-CN`，GPL-3.0。切换回中文固件时，运行的仍是未改成 songci1.0 的原包。

`update.fuf` 中的 Info 字段是 `songci1.0`。

firmware.dfu 的 SHA-256：

`42c8d0e3bac23e80c36db1888e96a45294c3a65be5e8434a28cd0bd29bfb4c55`

## 2. 升级包结构

`firmware/songci1.0/firmware-songci.tgz` 解开后是 `update/f7-update-songci1.0/`：

| 文件 | 作用 |
| --- | --- |
| `update.fuf` | 升级配置，Info 为 songci1.0，资源为 resources.tar.gz |
| `firmware.dfu` | STM32WB55 固件镜像 |
| `updater.bin` | 升级加载器 |
| `radio.bin` | 无线核相关镜像 |
| `resources.tar.gz` | SD 卡资源，包括外部应用、插件、脚本、音乐和菜单 |
| `splash.bin` | 启动画面数据 |
| `firstboot.bin` | 首次启动数据 |

资源解开后位于 `firmware/songci1.0/resources/`。顶层目录：

- `.config/`：含 `mainmenu_apps.txt`
- `apps/`：外部应用和脚本
- `apps_data/`：插件和数据
- `asset_packs/`
- `dolphin/`
- `infrared/`
- `music/`
- `nfc/`
- `u2f/`
- `wav_player/`
- `zh_fonts/`
- `Manifest`

songci1.0 没有中文固件资源里的 `badusb` 目录。

## 3. 运行方式

flipper sc 不把 songci1.0 翻译成 Android 程序。`libflipper_emu.so` 模拟 STM32WB55，加载 `firmware.dfu`，并提供屏幕、按键、存储和部分板级芯片模型。固件自己绘制 128×64 画面。

应用负责：

- 选择并展开固件包
- 把虚拟按键送进模拟器
- 显示帧缓冲
- 在开关打开时，把手机能力桥接到模拟串口、BLE、NFC、红外和 USB 主机
- 同步手机时间和电量

## 4. 开机动画

1.6 删除了应用层开机动画。songci1.0 在固件启动流程中绘制：

1. 水墨淡入，同时出现“宋词886开发制作”
2. 停留
3. 淡出
4. 进入桌面

大约 3.2 秒。官方固件和中文固件不画这句文字。中文固件帧缓冲显示的是 Momentum 开机标志。

`firmware.dfu` 里没有以 UTF-8 或 GBK 明文保存“宋词886开发制作”。文字是固件绘制出来的，电脑截图能看到它。截图在 `docs/images/`。

## 5. 主菜单

见 `resources/.config/mainmenu_apps.txt`。从左到右的交付记录是：

1. Apps
2. Phone WiFi
3. Phone Net
4. Phone BT
5. NFC
6. Phone Music
7. Infrared
8. IR Remote
9. Phone USB
10. Mass Storage
11. U2F
12. MTP
13. Phone GPS
14. GPS（GPS NMEA）
15. Music Player
16. Calculator
17. Passport
18. Clock Settings，屏幕上显示为 Clock & Alarm
19. Momentum

电脑上 `loader list` 只剩 NFC、红外、U2F、Momentum。

## 6. 工具结构

songci1.0 工具文件 244 个，复制在 `firmware/songci1.0/工具/`，保留原目录。

新增目录是 `apps/Phone/`，其中 6 个桥接应用：

- `phone_wifi.fap`
- `phone_net.fap`
- `phone_bt.fap`
- `phone_music.fap`
- `phone_usb.fap`
- `phone_gps.fap`

它们的 API 是 87.1。与 1.6 assets 对照：前五个中除 USB 外，对应 `*_87.fap`；`phone_usb.fap` 直接对应 assets 中的同名文件。

GPIO 目录只留 `apps/GPIO/GPS/gps_nmea.fap`。

## 7. 相对中文固件的删减

中文固件工具文件 415 个，songci1.0 为 244 个。songci1.0 少 177 个，多 6 个 Phone 应用。

因手机没有对应硬件而整类拿掉的，包括：

- Sub-GHz。手机没有 CC1101。
- 125 kHz RFID、T5577、UHF。手机 NFC 是 13.56 MHz，不能代替低频 RFID。
- iButton。
- GPIO 外设。GPS NMEA 留下，因为手机可以把 NMEA 送到模拟串口。
- 红外接收类，例如 IR Scope。
- 依赖 Flipper 作为 USB 设备、而普通 Android 应用做不到的项目。

攻击或破解用途的原工具没有放进 songci1.0，包括 Bad KB、BLE Spam、BLE Killer、ESP WiFi 相关攻击工具、NFC 密钥类工具等。原文件如果存在于官方或中文固件资源中，只归档在 `工具/`。

Bluetooth 目录整类拿掉。手机蓝牙改由 Phone BT 使用。

## 8. 手机能力

songci1.0 默认打开 WiFi、蓝牙、NFC、红外、GPS 穿透，USB 主机默认打开。

| 功能 | 结果 |
| --- | --- |
| Phone WiFi | 扫描手机看到的网络，可在固件内输入密码并请求连接。Android 10 及以上有系统确认框 |
| Phone Net | 查看手机网络，并可做简单 HTTP 读取 |
| Phone BT | 扫描、配对、PIN、连接。广播由手机发出 |
| NFC | 前台读卡，Ultralight 页可写回。卡片模拟未实现 |
| Phone Music | 播放 MP3 |
| Music Player | 只播 FMF/RTTTL |
| 红外 | 发射走手机红外。魅族 21 不接收 |
| Phone GPS / GPS NMEA | 手机定位 |
| Phone USB | USB 主机 / OTG |
| Mass Storage、U2F、MTP | 可在模拟环境打开，不接管手机 USB 口 |
| 时间、电量 | 跟随手机 |

## 9. 和另外两套固件的关系

| 项目 | songci1.0 | 官方 1.5.1 | 中文 CN v1.1.6 |
| --- | --- | --- | --- |
| 默认启动 | 是 | 否 | 否 |
| API | 87.1 | 88.2 | 87.1 |
| 资源格式 | resources.tar.gz | resources.ths | resources.tar.gz |
| Phone 工具位置 | 资源内 `apps/Phone/`，并在主菜单 | 打开开关后写入 GPIO / Media | 打开开关后写入 GPIO / Media |
| 开机动画 | 固件内绘制宋词886开发制作和水墨 | 原来的开机画面 | Momentum 开机画面 |
| 虚拟 SD | `sd-songci.records` | `sd-official.records` | `sd-cn.records` |

## 10. 未验证事项

没有在魅族 21 上验证安装、默认进入 songci1.0、横屏外观、全屏、开机动画观感，以及真实的 Wi-Fi、蓝牙、红外、NFC、GPS、扬声器和 OTG。
