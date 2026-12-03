# 🎧 音跃 SonicRoute · 安卓版

[![适用系统为 Android 10 及以上](https://img.shields.io/badge/Android-10%2B-337A4B?logo=android&logoColor=white)](#install) [![开源许可证为 GPL 第 3 版](https://img.shields.io/badge/%E8%AE%B8%E5%8F%AF%E8%AF%81-GPL--3.0-326DA8)](LICENSE)

SonicRoute 安卓版既可以连接 Windows 版 SonicRoute，也可以在手机上独立使用。

- **连接电脑共享声音。** 在手机的「电脑」页与同一局域网内的 SonicRoute Windows Full 版配对，就能用电脑耳机听手机音乐，也能用手机听电脑声音。经手机授权，还可以把手机画面投到电脑。
- **手机独立使用，按应用转发声音。** 例如，音乐正从手机扬声器播放时，在「声音 → 应用输出」选中音乐应用，点「同时播放」并选择已连接的蓝牙耳机。扬声器和耳机会同时播放这首歌，其他应用仍走各自原来的输出。你也可以把音乐应用直接切到耳机，让它只在耳机上播放。

可选输出以手机实际识别的设备为准，包括蓝牙耳机、蓝牙音箱、有线耳机和 USB 音频设备。调整第三方应用的输出需要通过 Shizuku 或直接 Root 取得音频路由权限。「同时播放」还需要所选应用允许捕获声音。[手机本机输出与兼容性](docs/native-app-routing.md)

[安装安卓版](#install) · [第一次连接电脑](#pair) · [常见问题](#faq) · [支持 SonicRoute](#support) · [SonicRoute 电脑版](https://github.com/kunkunkunQoQ/SonicRoute)

<p>
  <a href="docs/images/source-app.png"><img src="docs/images/source-app.png" width="350" align="top" alt="来源应用窗口按包名搜索，结果显示 MT 管理器的名称和安装图标"></a>
  <a href="docs/images/share-scope.png"><img src="docs/images/share-scope.png" width="212" align="top" alt="小米的系统共享窗口，应用范围已选为共享一个应用"></a>
</p>

<sub>小米 13 实机界面。左图是「声音 → 应用输出」中的应用搜索。右图是点「在电脑播放手机声音」时弹出的 Android 授权窗口。</sub>

<a name="install"></a>

## 🚀 安装与快速上手

安卓版 1.2 支持 **Android 10 及以上**。[下载正式版 APK](https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.2/SonicRoute-Android-v1.2.apk) · [发布说明与校验文件](https://github.com/kunkunkunQoQ/SonicRoute-App/releases/tag/v1.2)

1. 在手机上下载并打开 APK。若系统询问安装来源，按提示允许本次安装。
2. 打开 SonicRoute，在「声音」页调节手机媒体音量。点「音频设备」可以查看当前输出，用试听音确认声音从哪里播放。

已安装 1.0 或 1.1 正式版的用户可直接覆盖升级，保留原有配对、快捷应用与设置。早期调试版与正式版的签名不同，若从调试版换装正式版需先卸载，届时其本地配对和设置也会清除。

<details>
<summary>用命令行生成 APK</summary>

[下载安卓源码](https://github.com/kunkunkunQoQ/SonicRoute-App/archive/refs/heads/main.zip)，解压后用 Android Studio 打开含 `settings.gradle.kts` 的目录。也可准备 JDK 17 或 21、Android SDK Platform 35 和 Build Tools 35.0.1，在项目根目录运行对应命令。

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

通过 SonicRoute App 连接时，Windows 按正在播放的手机应用显示图标。在 Windows 2.00 及以上 Full 的设备页打开「智能音量」，可以减小手机声音在电脑上播放时的音量突变。这个开关默认关闭，对所有通过 App 连接的手机生效。

需要按手机应用分别设置智能音量、在电脑版固定应用、传输文件或同步剪贴板时，请选择已授权的无线调试或 USB 调试（ADB）。同一台手机可绑定 App 和 ADB 两种连接。[Windows 连接说明](https://github.com/kunkunkunQoQ/SonicRoute/blob/master/docs/sonicroute-windows-android.md)

## ✨ 常用功能

手机连接电脑后，展开 SonicRoute 的连接通知，可直接点「听电脑声音」「共享手机声音」或「投屏」。一台电脑在线时直接使用它，多台在线时先选择目标。手机分享声音或画面时按 Android 提示选择共享范围。正在使用的按钮会变成对应的停止操作。

在两个设备上同时播放时，展开 SonicRoute 通知，点「−」或「＋」就能调第二路音量，每次调 10 个百分点。通知显示第二路实际生效的音量，也可以一键静音、恢复或停止第二路。原设备继续按原音量播放。单独切换应用输出时，通知提供「恢复系统输出」。

| 想做什么 | 在哪里操作 |
| --- | --- |
| 用电脑耳机听手机音乐 | 点「电脑 → 在电脑播放手机声音」。确认共享后，电脑自动播放；Android 10 至 13 也可按单应用或全部可捕获媒体声音选择范围（系统限制或锁屏暂停捕获时给出提示）。手机上的「发送音量」可单独调节电脑收到的声音。 |
| 用手机听电脑声音 | 配对后，在手机点「电脑 → 在手机播放电脑声音」就开始收听。只有一台电脑在线时会自动选中它，再点一次即可停止。 |
| 把手机画面投到电脑 | 在手机「电脑」页点「共享应用画面或整个屏幕」，按系统提示选择内容（同时共享声音时复用本次投影授权）。Android 10 至 13 的按钮叫「共享整个屏幕」。也可从 Windows 的手机设备行发起投屏。 |
| 用悬浮球快捷操作 | 在「设置 → 悬浮球」开启悬浮球并授予「显示在其他应用上层」权限，可自定义大小、不透明度、贴边、闲置淡化、仅连接电脑时显示与新请求提醒；轻触即可原地切快捷应用输出、调音量或处理电脑连接与共享请求。 |
| 把常用应用放到首页 | 在「声音 → 快捷应用」点「添加」，按名称或包名搜索。点已添加的应用可展开播放设备、同时播放与打开应用入口，长按应用行可弹出确认移除快捷入口。 |
| 在首页控制正在播放的歌曲 | 「设置」开启「媒体共享」且授权后，「声音」页显示播放器图标、歌名和歌手。点右侧按钮即可暂停、继续或切歌。 |
| 更换主题色 | 在「设置 → 主题色」选择紫罗兰、海蓝、青绿或陶土橙。颜色立即生效，切换深浅模式和重开应用都会保留。 |
| 切换语言、检查更新或导出诊断 | 在「设置 → 语言」支持跟随系统及 9 种语言；在「设置 → 关于」可查看版本、手动检查新版本、开启有界兼容性报告并导出本地日志（`SonicRoute-Android-compatibility.txt`），或前往 GitHub 项目主页。 |
| 让一个应用单独用手机的蓝牙耳机或扬声器 | 在「声音」顶部选择有路由权限的 Shizuku 或直接 Root。展开正在播放的快捷应用，点耳机。勾选表示已经读回该应用的实际输出。想让其余应用走扬声器，先把系统媒体输出设为手机扬声器。 |
| 让一个应用同时在多个设备播放 | 展开快捷应用，在「此应用的播放设备」下方的「同时播放」区域直接点选设备（支持多选）。在原处就能调整「捕获音量」、静音或停止。临时使用的应用也可从「应用输出」操作。需要来源允许捕获且系统支持。[本机输出说明](docs/native-app-routing.md) |
| 拔下耳机后自动调低音量 | 在「设置 → 音量自动化」添加规则，例如为「有线耳机断开」设置 20% 媒体音量。点规则可编辑，旁边的开关能暂停或恢复。 |

<details>
<summary>查看首页同时播放和音量调节</summary>

<p>
  <a href="docs/images/simultaneous-start.png"><img src="docs/images/simultaneous-start.png" width="230" align="top" alt="在应用的输出设备下直接点同时播放到已连接的蓝牙设备"></a>
  <a href="docs/images/simultaneous-volume.png"><img src="docs/images/simultaneous-volume.png" width="230" align="top" alt="同一应用行内调整蓝牙端捕获音量，或停止同时播放"></a>
</p>

Android 15 模拟器连接独立 A2DP 接收端的实际界面。接收端验证了音量变化，原应用同时在扬声器播放。

</details>

<details>
<summary>查看声音首页和设置</summary>

<p>
  <a href="docs/images/home-quick-apps.png"><img src="docs/images/home-quick-apps.png" width="230" align="top" alt="声音首页，已固定的测试音源选择了蓝牙输出，手机媒体总输出为扬声器"></a>
  <a href="docs/images/settings.png"><img src="docs/images/settings.png" width="230" align="top" alt="设置页直接提供主题、语言、自动化和播放开关"></a>
</p>

左图来自 Android 15 模拟器。已固定的独立音源正在从蓝牙耳机播放，系统媒体输出仍为扬声器。右图为 Android 10 模拟器的设置页。

<p>
  <a href="docs/images/compact-player.png"><img src="docs/images/compact-player.png" width="360" align="top" alt="声音页用一行显示应用图标、歌名、歌手和播放控制"></a>
  <a href="docs/images/theme-color.png"><img src="docs/images/theme-color.png" width="200" align="top" alt="主题色选择框展示四个色样，当前选中海蓝"></a>
</p>

Android 10 上使用海蓝主题色的播放器和设置选项。左图为测试音轨播放时从首页截取的完整控件。

</details>

<details>
<summary>查看手机上的音频设备与自动化规则</summary>

<p>
  <a href="docs/images/audio-devices.png"><img src="docs/images/audio-devices.png" width="230" align="top" alt="音频设备页显示当前输出、可试听的手机扬声器以及蓝牙设备入口"></a>
  <a href="docs/images/volume-rules.png"><img src="docs/images/volume-rules.png" width="230" align="top" alt="音量自动化页中，蓝牙设备接入时设为百分之三十三媒体音量，右侧开关可暂停规则"></a>
</p>

</details>

<a name="faq"></a>

## ❓ 常见问题

**直接 Root 播放五分钟后要重新点吗？** 不用。让一个应用切到耳机或同时在两个设备播放后，SonicRoute 会在播放期间自动复核授权。授权仍有效就继续使用原来的输出和音量。若复核失败，检查 Root 管理器里的 SonicRoute 授权，再从快捷应用重新开始。设为「每次询问」的管理器可能会弹出确认。[手机本机应用输出](docs/native-app-routing.md)

**手机 App 能像电脑的无线调试一样，把一个应用单独送到电脑吗？** 如果要看画面，Android 14 及以上可以在系统投屏窗口选一个应用，电脑版显示它的镜像。通过 ADB 打开应用时，电脑版还可以为它创建独立的虚拟屏并发送输入。如果只要声音，手机可按应用共享允许捕获的播放音频；应用的捕获策略和手机权限会影响结果。要把抖音从蓝牙耳机切到手机扬声器，用「声音 → 应用输出」，手机会读回抖音的实际播放设备。[屏幕共享](docs/screen-transport.md) · [Android 播放捕获说明](https://developer.android.com/media/platform/av-capture) · [手机本机应用输出](docs/native-app-routing.md)

**需要 Root 或 Shizuku 吗？** 添加快捷应用、调节手机媒体音量、配对、收听电脑声音和经系统授权投屏都可以使用普通权限；启用悬浮球需额外授予「显示在其他应用上层」权限。切换第三方应用输出时，在「声音」顶部选择 Shizuku Shell、Shizuku Root 或直接 Root。手机会记住你的选择，包括切回普通权限。下次打开时会核实授权。若授权已撤销，恢复授权后再点一次所选方式即可。Shizuku 需自行安装和启动。[权限与兼容性](docs/permissions.md)

**为什么点「在电脑播放手机声音」会出现系统投屏窗口？** Android 的播放捕获使用系统投屏授权。Android 10 至 13 提供整屏选项，Android 14 及以上还可提供单应用选项。如果系统没有告诉 SonicRoute 你选中了哪个应用，手机会再让你指定声音来源，也可以选择共享所有可录制的媒体声音。部分播放器会禁止录制其声音。[声音共享说明](docs/media-transport.md)

**哪个音量滑块管哪一路声音？** 首页顶部调节手机媒体音量。「捕获音量」只调节该应用在第二个本地设备上的声音。「电脑」页的「发送音量」只调节共享给电脑的声音。单应用原生输出的独立音量取决于手机系统，支持「声音助手」的小米提供相应设置入口。[应用输出与独立音量](docs/native-app-routing.md)

## 📚 文档与反馈

- **连接与共享**　[配对协议](docs/protocol.md) · [屏幕共享](docs/screen-transport.md) · [音频与媒体控制](docs/media-transport.md)
- **兼容与开发**　[真机实测与已知限制](docs/verified-handoff-20261128.md) · [工程架构](docs/architecture.md) · [构建依赖](docs/dependencies.md) · [开发路线图](docs/roadmap.md)
- **反馈问题**　请注明手机型号、Android 版本，以及问题发生在「声音」还是「电脑」页。[安卓端问题反馈](https://github.com/kunkunkunQoQ/SonicRoute-App/issues)

<a name="support"></a>

## 💖 支持 SonicRoute

SonicRoute 安卓版免费开源。如果你喜欢让音乐应用单独走蓝牙耳机，或是习惯戴着电脑耳机听手机里的歌，欢迎通过[爱发电](https://afdian.com/a/koukou021)请作者喝杯咖啡，支持安卓版的开发和机型适配。

你也可以给安卓仓库点个 Star，或把 SonicRoute 推荐给同样需要按应用切换声音输出的朋友。

SonicRoute 采用 GNU 通用公共许可证第 3 版。[许可证全文](LICENSE)
