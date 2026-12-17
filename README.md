# 凑企鹅导乘屏

兼容凯伦固件的安卓程序。

这是一个安卓 App：在安卓设备上运行凯伦屏（导乘屏）的 ARM Linux 固件，
把画面显示出来、并通过串口向固件发送报站数据。

- 不内置固件，也不内置素材（含方正综艺体等商业字体）：请自行导入官方更新包（如 `liuzhou.rar` / `liuzhou崇明(2).rar` 里的 `liuzhou/system/pic-liuzhou388` 等），
  由 App 解到自己的私有目录后运行；画面底图、字体、配置同样来自该更新包。
- 许可证：GPL-2.0（见 `LICENSE`）。
- 内核/运行环境：App 自带一个 32 位 ARM 的 `libldlinux.so` 加载器与 Qt/glibc 运行库，
  用来把固件跑起来并读取它写的帧缓冲。
- 仓库内附带的字体只有文泉驿正黑（GPL2 与字体嵌入例外）和 DOS16 点阵字体；
  方正综艺体、SimHei 等商业字体不随仓库分发，需由用户导入的更新包提供。
- 声明与免责：`DISCLAIMER.md`；桥协议（WebSocket 8899）：`docs/websocket-bridge.md`；
  系统限制与运行条件：`docs/系统限制.md`。
- 文中的 **nxbus** 指手机端的报站 App「**瑞希报站模拟器**」（nxbus）。串口桥（WebSocket 8899）
  就是给它连的。

## 怎么用

1. 安装 `dist/LzScreen-android4.apk`。
2. 没有导入固件时会显示欢迎界面，点「导入官方更新包（.zip）…」选择更新包
   （更新包原样是 rar，请先转成 zip，Android 自带解压只认 zip）。
3. 选一套已导入的固件，保存并启动。
4. 用「串口桥（连手机）」或 USB 串口向屏发送报站数据。

## 构建

需要 Android SDK（build-tools 37.0.0 与 android-34 platform）、JDK 21、Node.js。

```bash
# 通过环境变量指定本机路径（不写进仓库）：
export ANDROID_SDK=/path/to/android-sdk
export JAVA_BIN=/path/to/jdk-21/bin
export KEYSTORE=/path/to/your.keystore     # 可选，默认用工程内 debug.keystore
export KS_PASS=yourpassword                # 可选
node build.js
```

产物：`dist/LzScreen-android4.apk`。

## 许可

本程序以 GNU General Public License version 2 开源，详见 `LICENSE`。

## 鸣谢

- App 图标与启动页使用的企鹅形象是 Linux 的吉祥物 **Tux**（原图由 **Larry Ewing** 用
  [GIMP](https://www.gimp.org/) 创作）。Tux 可自由使用、修改（包括商业用途），
  条件是有人问起时署名 Larry Ewing 与 GIMP 是作者。原图：
  http://isc.tamu.edu/~lewing/linux/
- 中文等宽点阵字体来自 `boot_font.ttf`（DOS16 Mixed v8）；文泉驿正黑（GPL2 +
  字体嵌入例外）用于屏上字体回退。
