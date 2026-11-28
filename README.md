# 🎧 音跃 SonicRoute · 安卓版

[![适用系统为 Android 10 及以上](https://img.shields.io/badge/Android-10%2B-337A4B?logo=android&logoColor=white)](#install) [![开源许可证为 GPL 第 3 版](https://img.shields.io/badge/%E8%AE%B8%E5%8F%AF%E8%AF%81-GPL--3.0-326DA8)](LICENSE)

**耳机连在电脑上，也能用它听手机里的音乐。** SonicRoute 还可以把电脑声音送到手机，或把手机画面投到电脑。离开电脑后，你仍可在手机上调节媒体音量，设置耳机接入或断开时的音量。

[安装安卓版](#install) · [第一次连接电脑](#pair) · [常见问题](#faq) · [SonicRoute 电脑版](https://github.com/kunkunkunQoQ/SonicRoute)

<p>
  <a href="docs/images/source-app.png"><img src="docs/images/source-app.png" width="350" align="top" alt="来源应用窗口按包名搜索，结果显示 MT 管理器的名称和安装图标"></a>
  <a href="docs/images/share-scope.png"><img src="docs/images/share-scope.png" width="212" align="top" alt="小米的系统共享窗口，应用范围已选为共享一个应用"></a>
</p>

<sub>小米 13 实机界面。左图是「声音 → 应用输出」中的应用搜索。右图是点「在电脑播放手机声音」时弹出的 Android 授权窗口。</sub>

<a name="install"></a>

## 🚀 安装与快速上手

安卓版 1.0 支持 **Android 10 及以上**。目前本仓库提供源码，尚未发布可直接下载的正式 APK。

1. [下载安卓源码 ZIP](https://github.com/kunkunkunQoQ/SonicRoute-App/archive/refs/heads/main.zip)，解压后用 Android Studio 打开含 `settings.gradle.kts` 的目录。
2. 等待项目同步，选择已连接的安卓手机，运行 `app` 即可安装。也可以用下方命令生成 APK，再传到手机上安装。
3. 打开 SonicRoute，在「声音」页调节手机媒体音量。点「音频设备」可以查看当前输出，用试听音确认声音从哪里播放。

<details>
<summary>用命令行生成 APK</summary>

准备 JDK 17 或 21、Android SDK Platform 35 和 Build Tools 35.0.1，在项目根目录运行对应命令。

| 系统 | 构建命令 |
| --- | --- |
| Windows | `.\gradlew.bat :app:assembleDebug` |
| macOS 或 Linux | `./gradlew :app:assembleDebug` |

生成的安装包位于 `app/build/outputs/apk/debug/app-debug.apk`。[完整构建环境](docs/dependencies.md)

</details>

<a name="pair"></a>

### 第一次连接电脑

1. 把手机和电脑连到同一局域网。手机打开「电脑」，点「配对电脑」。如果已配对过其他电脑，展开「配对管理」，点「配对新电脑」。
2. 在支持 App 互联的 **Windows Full 版**打开「设备 → 连接设备 → Android」，查找附近手机，选中手机上显示的名称。
3. 核对两端显示的 **8 位数字**，一致时分别确认。配对后，可以从手机直接收听这台电脑的声音。以后只要手机「接收」开着，回到同一网络就会尝试重连，无需开启无线调试。[电脑版与互联说明](https://github.com/kunkunkunQoQ/SonicRoute/blob/master/docs/sonicroute-windows-android.md)

通过 SonicRoute App 连接时，Windows 按正在播放的手机应用显示图标。需要在电脑版固定应用、设置手机智能音量、传输文件或同步剪贴板时，请在「设备 → 连接设备 → Android」选择无线调试（ADB）。同一台手机可绑定这两种连接。[Windows 连接说明](https://github.com/kunkunkunQoQ/SonicRoute/blob/master/docs/sonicroute-windows-android.md)

## ✨ 常用功能

手机连接电脑后，展开 SonicRoute 的连接通知，可直接点「听电脑声音」「共享手机声音」或「投屏」。一台电脑在线时直接使用它，多台在线时先选择目标。手机分享声音或画面时按 Android 提示选择共享范围。正在使用的按钮会变成对应的停止操作。

| 想做什么 | 在哪里操作 |
| --- | --- |
| 用电脑耳机听手机音乐 | 手机「电脑 → 在电脑播放手机声音」。确认共享后，电脑自动沿用已选的可用输出，首次使用系统默认输出。想换耳机或音箱时再到 Windows 切换。手机会继续播放。 |
| 用手机听电脑声音 | 配对后，在手机点「电脑 → 在手机播放电脑声音」就开始收听。只有一台电脑在线时会自动选中它，再点一次即可停止。 |
| 把手机画面投到电脑 | 在手机「电脑」页点「共享应用画面或整个屏幕」，按系统提示选择内容。Android 10 至 13 的按钮叫「共享整个屏幕」。也可从 Windows 的手机设备行发起投屏。 |
| 把常用应用放到首页 | 在「声音 → 快捷应用」点「添加」，按名称或包名搜索。点已添加的应用可展开输出选项，也可从该行打开应用或移除快捷入口。 |
| 让一个应用单独用手机的蓝牙耳机或扬声器 | 在「声音」顶部选择已授权的 Shizuku 或直接 Root。展开快捷应用，点已连接的耳机或扬声器。手机读回实际输出后才点亮设备。临时使用的应用也可从「应用输出」进入。 |
| 让同一个应用同时在两个设备播放 | 在应用输出的「更多选项」中点「同时播放到其他设备」，选择第二个输出。如果刚才的切换未生效，也可直接点「同时在…播放」。原设备会继续播放，点「停止同时播放」即可结束。需要应用允许捕获且系统支持。[本机输出说明](docs/native-app-routing.md) |
| 拔下耳机后自动调低音量 | 在「设置 → 自动化」添加规则，例如为「有线耳机断开」设置 20% 媒体音量。SonicRoute 在手机上运行时就能执行这条规则。 |

<details>
<summary>查看声音首页和设置</summary>

<p>
  <a href="docs/images/home-quick-apps.png"><img src="docs/images/home-quick-apps.png" width="230" align="top" alt="声音首页顶部的四种权限方式，已固定的测试音源实际使用手机扬声器"></a>
  <a href="docs/images/settings.png"><img src="docs/images/settings.png" width="230" align="top" alt="设置页直接提供主题、语言、自动化和播放开关"></a>
</p>

两图来自 Android 10 模拟器。左图中，独立测试应用正在播放，Shizuku Root 已确认它使用扬声器。

</details>

<details>
<summary>查看手机上的音频设备与自动化规则</summary>

<p>
  <a href="docs/images/audio-devices.png"><img src="docs/images/audio-devices.png" width="230" align="top" alt="音频设备页显示当前输出、可试听的手机扬声器以及蓝牙设备入口"></a>
  <a href="docs/images/volume-rules.png"><img src="docs/images/volume-rules.png" width="230" align="top" alt="自动化页中，蓝牙音频设备断开时将媒体音量设为百分之二十的规则已启用"></a>
</p>

</details>

<a name="faq"></a>

## ❓ 常见问题

**手机 App 能像电脑的无线调试一样，把一个应用单独送到电脑吗？** 如果要看画面，Android 14 及以上可以在系统投屏窗口选一个应用，电脑版显示它的镜像。通过 ADB 打开应用时，电脑版还可以为它创建独立的虚拟屏并发送输入。如果只要声音，手机可按应用共享允许捕获的播放音频；应用的捕获策略和手机权限会影响结果。要把抖音从蓝牙耳机切到手机扬声器，用「声音 → 应用输出」，手机会读回抖音的实际播放设备。[屏幕共享](docs/screen-transport.md) · [Android 播放捕获说明](https://developer.android.com/media/platform/av-capture) · [手机本机应用输出](docs/native-app-routing.md)

**需要 Root 或 Shizuku 吗？** 添加快捷应用、调节手机媒体音量、配对、收听电脑声音和经系统授权投屏都可以使用普通权限。切换第三方应用的输出时，在「声音」顶部点选 Shizuku Shell、Shizuku Root 或直接 Root。Shizuku 需要自行安装和启动，选择器会提示当前可用的方式。[权限与兼容性](docs/permissions.md)

**为什么点「在电脑播放手机声音」会出现系统投屏窗口？** Android 的播放捕获使用系统投屏授权。Android 10 至 13 提供整屏选项，Android 14 及以上还可提供单应用选项。如果系统没有告诉 SonicRoute 你选中了哪个应用，手机会再让你指定声音来源，也可以选择共享所有可录制的媒体声音。部分播放器会禁止录制其声音。[声音共享说明](docs/media-transport.md)

**可以单独调低某个手机应用的音量吗？** 首页上方的滑块调节手机媒体音量。应用同时播放到第二个设备并确认成功后，该应用行会显示专属滑块，可调节附加输出，点图标可以静音和恢复。原应用在手机或耳机上的音量可由支持「声音助手」的小米系统调节，快捷应用行提供系统设置入口。[应用输出与独立音量](docs/native-app-routing.md)

## 📚 文档与反馈

- **连接与共享**　[配对协议](docs/protocol.md) · [屏幕共享](docs/screen-transport.md) · [音频与媒体控制](docs/media-transport.md)
- **兼容与开发**　[真机实测与已知限制](docs/verified-handoff-20261128.md) · [工程架构](docs/architecture.md) · [构建依赖](docs/dependencies.md) · [开发路线图](docs/roadmap.md)
- **反馈问题**　请注明手机型号、Android 版本，以及问题发生在「声音」还是「电脑」页。[安卓端问题反馈](https://github.com/kunkunkunQoQ/SonicRoute-App/issues)

SonicRoute 采用 GNU 通用公共许可证第 3 版。[许可证全文](LICENSE)
