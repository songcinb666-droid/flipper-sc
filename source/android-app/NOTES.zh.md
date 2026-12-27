# flipper sc 1.7 说明

启动器名称仍是 `flipper sc`，包名仍是 `sc.flipper`。屏幕内容继续由正在运行的 Flipper 固件绘制。

这台构建环境没有魅族 21，也没有 `/dev/kvm`。Android 模拟器只能用软件模拟。系统服务起来过，但安装 1.6 APK 时包管理服务中断，随后屏幕保持黑屏，应用没有成功装进模拟器。**这份 1.6 APK 没有装到魅族 21 上，也没有在模拟器里跑起来。** 横屏机身、全屏和设置菜单没有手机或模拟器界面截图。下面写“已实现”的，是代码已经接上。写“电脑上已核对”的，是用同一套模拟核心跑固件，截图来自固件自己的 128×64 帧缓冲，不是 Android 覆盖层。手机上的 USB 设备、Wi-Fi 连接、蓝牙配对、红外发射、NFC 读卡、扬声器播放、权限弹窗和安装过程都还没有实测。

版本：versionName 1.7，versionCode 8，只有 arm64-v8a。原生库 `libflipper_emu.so` 的 LOAD 段按 16384 字节对齐。APK 用 `apksigner verify --min-sdk-version 21` 核对，v1、v2、v3 签名都通过。APK 的 SHA-256 是 `70799063d8038632995f745f362223f0859b93d9e425cd0e5497fa85a19bfb2f`。用户歌曲 `user-song.mp3` 的 SHA-256 仍是 `4e6d330355e253233df6b106c49a67164091bf175f824a4b63232a9b62f888bb`。原来的 1.6 签名密钥不在本机构建环境里，1.7 使用新生成的密钥。证书 SHA-256 与 1.6 不同，手机上可能需要先卸载 1.6 再安装。

## 1.7 改了什么

模拟按键按下时，手机会短震一下。设置菜单可以打开或关闭“按键震动”，并在弱、中、强之间调节强度。默认打开，强度为中。这项设置会保存。固件振动马达仍走原来的 `Speaker` 通路；固件正在振动时，按键点击震动会让开，避免打断固件振动。

横屏背景可以保持原来的深色，也可以改成白色、蓝色或粉色。默认仍是原来的深色。浅色背景上，底部说明和状态文字改成深色，保证还能看清。

这份 1.7 没有装到魅族 21 上。按键震动和横屏背景没有实机手感或截图。

没有加入 WiFi 攻击、蓝牙攻击、解除认证、邪恶门户、用于攻击的抓包、BLE 垃圾广播、NFC 密钥破解或改 UID 的流程。没有实现 BadUSB，也没有 USB HID 按键注入或脚本载荷执行。

## 魅族 21 上可以按这个顺序试

1. 安装 `flipper-sc-1.6.apk`。
2. 打开应用。默认进入 songci1.0，默认横屏。songci1.0 自己在固件屏幕上画“宋词886开发制作”和水墨淡入淡出，大约 3.2 秒后进入桌面。启动时仍可能提示没有出厂密钥，按返回关掉。
3. 点“设置”。全屏、固件切换、WiFi、蓝牙、NFC、红外、GPS、USB 主机都在这里。
4. 主菜单左右键可以看到 Phone WiFi、Phone BT、NFC、Phone Music、Infrared、Phone USB 等。
5. 播放用户歌曲：打开 Phone Music，选 User song，按 OK。
6. 导入自己的工具：设置里点“导入工具文件”。

系统可能会要定位、附近设备、蓝牙、通知权限。插上 USB 设备后，打开它时系统还会要 USB 权限。Android 12L 及以下还会要存储读取权限。Wi-Fi 扫描和定位在多数手机上还要求系统定位开关打开。

## 1.6 改了什么

### 1. 全屏

已实现。设置里有“全屏”开关。打开后隐藏系统状态栏和导航栏。横屏全屏时，应用自己的顶栏也不画，只留机身、屏幕、按键，以及一个“设置”按钮。再点一次关闭全屏。

手机上没有打开过这个开关，所以没有全屏实机截图。

### 2. 横屏和实体机外观

已实现，默认锁定横屏。设置里仍可改成竖屏或跟随传感器。横屏时按实体 Flipper Zero 的布局画：橙色机身、顶部 18 针 GPIO 开孔、FLIPPER 字样、海豚图形、喇叭孔、屏幕靠左、右侧方向环、中间橙色 OK、旁边返回键。打开“调整当前方向的按钮位置”后，仍可拖动按钮。

这些机身和按键是应用画的外壳。中间屏幕里的像素仍由固件绘制。手机上没有跑过这个界面，所以没有横屏实机截图。

### 3. 开机动画改到固件里

应用里原来的软件开机动画已经删掉。官方固件、中文固件、songci1.0 启动时，应用都不再盖一层水墨画面。`MainActivity` 里已经没有开机覆盖层。

只有 songci1.0 在固件 `flipper_init()` 里画开机动画：先淡入水墨，显示“宋词886开发制作”，停留，再淡出，然后按原来的流程进入固件。官方固件和中文固件保持它们原来的开机画面。

电脑上已核对，截图直接取自模拟核心的固件帧缓冲：

- `songci-boot-text.png`：水墨还在淡入时，已经能看到“宋词886开发制作”。
- `songci-boot-hold.png`：停留时水墨块更满，文字仍在。
- `songci-boot-fade.png`：停留末段，水墨和文字仍在。
- `songci-boot-out.png`：淡出后文字消失，只剩稀疏墨点。
- `songci-boot-desktop.png`：随后进入 songci1.0 桌面。
- `cn-boot-momentum.png`：同一检查方式下，中文固件帧缓冲显示的是 Momentum 开机标志，没有这句文字。

这证明动画是 songci1.0 固件画在自己的屏幕上，不是应用盖上去的。手机屏幕上的最终效果没有实测。

### 4. 默认固件和三套固件切换

已实现。第一次打开默认 songci1.0。设置里可以切换到 songci1.0、官方固件 1.5.1、中文固件 Momentum CN v1.1.6。三套固件各自使用独立的虚拟 SD 卡。

中文固件包本身没有改成 songci1.0。电脑上对原版中文固件跑 `loader list`，仍能看到 Sub-GHz、125 kHz RFID、GPIO、iButton、Bad KB。切换回中文固件时，仍是原来的 Momentum CN v1.1.6。songci1.0 才是删改后的版本。

### 5. 中文固件工具审查，以及 songci1.0 菜单

审查对象是随应用附带的 Momentum Firmware CN v1.1.6。内部和菜单外部应用以固件 `loader list` 为准。外部应用以 songci1.0 资源包和虚拟 SD 卡目录为准。

电脑上 songci1.0 的 `loader list` 只剩：NFC、红外、U2F、Momentum。设置项仍是蓝牙、LCD 与通知、存储、电源、桌面、护照、系统、扩展模块、时钟和闹钟、输入、关于。Bad KB、Sub-GHz、GPIO、iButton、125 kHz RFID 已从加载列表拿掉。`loader open` 这些名字会返回找不到应用。二进制里仍可能留有旧名字字符串，但这些应用不会出现在加载列表里。

songci1.0 主菜单从左到右是：

1. Apps，打开仍保留的应用文件夹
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
14. GPS，也就是原来的 GPS NMEA
15. Music Player
16. Calculator
17. Passport
18. Clock Settings，屏幕上显示为 Clock & Alarm
19. Momentum

电脑上已按右键逐项截到上述菜单。菜单文件是 `/int/.mainmenu_apps.txt`。

Apps 文件夹里现在能看到 Games、GPIO、Infrared、Media 等。GPIO 里只留了 GPS NMEA。没有 Sub-GHz、RFID、iButton、Bluetooth 文件夹。

#### 从 songci1.0 拿掉的工具

手机没有这些硬件，所以整类拿掉：

- Sub-GHz 及其外部应用、播放列表、频谱、气象站、TPMS 等。手机没有 CC1101。
- 125 kHz RFID、T5577 写入、UHF。手机 NFC 是 13.56 MHz，不能代替低频 RFID。
- iButton。手机没有 1-Wire 触点。
- GPIO 外设应用，包括传感器、ESP 扩展板、NRF24、FlipperHTTP、Game Boy 配件、UART 回显示例。手机没有 Flipper 的 GPIO 排针。GPS NMEA 留下，因为手机可以把 NMEA 送到模拟串口。
- 红外接收类，例如 IR Scope。魅族 21 有红外发射，没有红外接收。
- 依赖 Flipper 自己当 USB 设备、而手机普通应用做不到的项目：USB HID、USB MIDI、XInput、USB CCB。

攻击或破解用途，按限制拿掉，即使原固件里有：

- Bad KB / Bad USB，以及 JS 的 badusb 插件。这是 USB HID 按键注入。
- BLE Spam、BLE Killer。
- ESP32 WiFi Marauder、ESP8266 Deauther、Evil Portal、Ghost ESP。
- NRF24 Mousejacker、嗅探和扫描类。
- Magspoof。
- NFC 的 mfkey、mifare fuzzer、nfc magic、ulc brute、ulcfkey、ulc relay、seader、mfc editor。
- Picopass：带 Loclass、Elite 字典攻击和 Elite 密钥生成，属于 NFC 密钥破解。
- SAFlip：可创建酒店锁密钥、生成 MIFARE 密钥、改 UID 并写卡。
- songci1.0 自带的 NFC 应用里，去掉了“提取 MFC 密钥”、MFKey32 破解随机数、解锁 NTAG/Ultralight、解锁 SLIX-L，以及编辑 UID、修改 UID。电脑上打开 NFC 后，菜单是读取、已保存、额外操作、手动添加。读取、保存、写入仍保留。读 MIFARE Classic 时，固件仍可能用自带密钥字典尝试读卡，这是原 NFC 读取流程的一部分，不是新加的破解工具。
- key copier、combo cracker、flipper wedge。
- RFID fuzzer、T5577 批量写入。
- iButton fuzzer。
- CAN tools。手机没有 CAN 收发器，而且原工具面向总线操作。

原中文固件里的 Bluetooth 目录整类拿掉。手机蓝牙改由 Phone BT 使用，不保留原来那些依赖 Flipper 蓝牙芯片的外部应用。

#### 留下并接到手机能力上的工具

- Phone WiFi：扫描、选择网络、输入密码、请求连接。Android 10 及以上仍会弹出系统确认框。
- Phone Net：查看手机网络是否在线，并可做简单 HTTP 读取。
- Phone BT：扫描、配对、输入 PIN、连接、可被发现。系统配对框仍可能同时出现。
- NFC：读卡。Ultralight 页写入可以写回贴近手机的标签。卡片模拟做不到，原因与 1.5 相同。
- Phone Music：播放 `/ext/music/user-song.mp3` 和测试 MP3。固件自带的 Music Player 仍只能播 FMF，不能播 MP3。
- Infrared、IR Remote，以及仍保留的红外空调遥控、通用遥控。发射走手机红外。没有接收。
- Phone GPS：显示手机坐标。
- GPS NMEA：读取手机送出的 NMEA。
- Phone USB：见下一节。
- Mass Storage、U2F、MTP：固件里的 USB 设备应用还在，菜单里也能打开。它们面对的是模拟器里的虚拟 USB。普通 Android 应用不能把手机 Type-C 口变成 Flipper 的 U 盘、U2F 钥匙或 MTP 设备。
- Calculator、Passport、Clock Settings、Momentum、Music Player。
- 游戏、Media 里的绘图和节拍器、Tools 里的计算器类和文本工具、JS 运行器、红外和存储相关脚本。这些不依赖 Flipper 专用射频。它们能不能在手机模拟环境里完整跑完，没有逐个打开实测。
- 时钟跟手机时间同步，电量和充电状态跟手机同步。这两项是应用写入模拟 RTC 和电池，1.5 已有，1.6 保留。

官方固件和未改动的中文固件仍按 1.5 的方式工作：Phone 工具在打开对应开关后写到虚拟 SD 卡的 GPIO / Media 目录。songci1.0 把这些工具直接放进主菜单的 Phone 目录，不再往 GPIO 里再写一份。songci1.0 默认打开 WiFi、蓝牙、NFC、红外、GPS 穿透。USB 主机默认打开。

### 6. USB

手机上的 USB 有两种方向。

USB 主机：手机通过 OTG 连接外面的设备。普通应用可以用 `UsbManager` 做这件事。songci1.0 的 Phone USB 走这条路：

- OK 列出已连接设备。
- 右键打开选中的设备。没有权限时，向手机请求 USB 权限。
- 左键从 USB 串口读一段文字。CDC 串口会设成 115200 8N1。查找串口时会跳过存储设备和 HID 设备，避免把 U 盘或键盘接口当成串口。
- 长按 OK 向串口发送 `ping`。
- 长按上键对 U 盘发送 SCSI Inquiry 和 Read Capacity，显示厂商、型号和容量。

电脑上已核对固件界面：Phone USB 能启动，发出 `USBHOST`，收到测试设备列表后显示 `2 devices`，分别是 DemoSerial 和 FlashDisk。这是模拟核心把测试回复送进串口，不是真的插上了 USB 设备。这台电脑没有在手机上插过 OTG 设备。

USB 设备：Flipper 自己插到电脑上时，可以把自己表现成串口、U 盘、U2F 或 HID。普通 Android 应用不能改手机的 USB 配置，也不能在没有 Root 和 ConfigFS 的情况下把 Type-C 口变成这些设备。因此：

- 没有做 BadUSB，也没有做 HID 键盘。
- 没有把手机变成 U 盘、U2F 或 MTP。固件里的 Mass Storage、U2F、MTP 仍可在模拟环境中打开，但不会接管魅族 21 的 USB 口。
- 应用清单声明了 `android.hardware.usb.host`，不是必须硬件。

### 7. 保留的 1.5 功能

代码里仍保留：可拖动按钮、Phone WiFi 扫描和密码、Phone BT 扫描配对和 PIN、红外发射、NFC 读取和 Ultralight 写回、GPS NMEA、手机时间同步、手机电量和充电同步、用户歌曲、导入工具文件、存储持久化、前台服务、中文和官方固件切换、声音通路、横屏、自定义布局。1.6 另外加上 songci1.0、全屏、实体机横屏外观和 USB 主机。

这些手机侧动作都没有在魅族 21 上重新实测。

## 没有在魅族 21 上验证的事项

- APK 安装、启动、默认进入 songci1.0。模拟器里也没有装上，因为软件模拟下包管理服务在安装时中断。
- 横屏机身、按键位置、全屏隐藏系统栏。因此没有横屏或全屏的应用界面截图。
- 固件开机动画在手机屏幕上的观感。电脑上只核对了固件帧缓冲。
- 真实 Wi-Fi 扫描、系统连接确认、蓝牙配对和 PIN。
- 红外是否真的从手机发出。
- NFC 读卡和 Ultralight 写回。
- GPS 定位和 NMEA。
- 用户歌曲是否从扬声器播出。
- OTG 设备列举、USB 权限框、串口收发、U 盘容量读取。
- 前台服务在按 Home 之后是否继续运行。
- 三套固件来回切换后，各自的虚拟 SD 卡是否还在。
