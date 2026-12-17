# 🎧 音跃 SonicRoute · 安卓版

[![版本：v1.3](https://img.shields.io/static/v1?label=%E7%89%88%E6%9C%AC&message=v1.3&color=34A853&logo=github&logoColor=white)](https://github.com/kunkunkunQoQ/SonicRoute-App/releases/tag/v1.3) [![系统：Android 10+](https://img.shields.io/static/v1?label=%E7%B3%BB%E7%BB%9F&message=Android+10%2B&color=337A4B&logo=android&logoColor=white)](#install) [![许可证：GPL-3.0](https://img.shields.io/static/v1?label=%E8%AE%B8%E5%8F%AF%E8%AF%81&message=GPL-3.0&color=326DA8)](LICENSE) [![下载量](https://img.shields.io/github/downloads/kunkunkunQoQ/SonicRoute-App/total?color=blue&label=%E4%B8%8B%E8%BD%BD%E9%87%8F)](https://github.com/kunkunkunQoQ/SonicRoute-App/releases) [![在爱发电赞助](https://img.shields.io/static/v1?label=&message=%E5%9C%A8%E7%88%B1%E5%8F%91%E7%94%B5%E8%B5%9E%E5%8A%A9&color=946CE6&logo=afdian&logoColor=white)](https://afdian.com/a/koukou021)

**让手机上的每个应用从你选的设备播放，并可与 Windows 电脑双向共享声音与画面。**

📥 [下载安装](#install) · [核心功能](#features) · [权限说明](#permissions) · [连接电脑](#pair) · [常见问题](#faq) · [SonicRoute 电脑版](https://github.com/kunkunkunQoQ/SonicRoute)

<table>
<tr>
<th scope="col" align="center">声音首页 · 权限切换与快捷应用（v1.2 截图）</th>
<th scope="col" align="center">设置页 · 主题、自动化与悬浮球（v1.2 截图）</th>
</tr>
<tr>
<td align="center" valign="top"><a href="docs/images/audio-home-v1.2.png"><img src="docs/images/audio-home-v1.2.png" width="260" alt="SonicRoute v1.2 声音首页：权限方式切换、媒体音量调节、快捷应用播放设备与同时播放"></a></td>
<td align="center" valign="top"><a href="docs/images/settings-v1.2.png"><img src="docs/images/settings-v1.2.png" width="260" alt="SonicRoute v1.2 设置页：主题色、语言、音量自动化、悬浮球与版本检查"></a></td>
</tr>
</table>

<a name="install"></a>

## 🚀 下载与安装

- **最新版本 v1.3**（Android 10 及以上）：[**下载正式版 APK**](https://github.com/kunkunkunQoQ/SonicRoute-App/releases/download/v1.3/SonicRoute-Android-v1.3.apk) · [发布说明与校验文件](https://github.com/kunkunkunQoQ/SonicRoute-App/releases/tag/v1.3)
- **升级说明**：1.0 / 1.1 / 1.2 正式版可直接覆盖升级并保留原有配对与设置；早期调试版需先卸载再装正式版。

<details>
<summary>从源码自行构建 APK</summary>

[下载源码 ZIP](https://github.com/kunkunkunQoQ/SonicRoute-App/archive/refs/heads/main.zip) 用 Android Studio 打开根目录，或准备 JDK 17 / 21、Android SDK Platform 35 与 Build Tools 35.0.1 在根目录执行：

| 系统 | 构建命令 |
| --- | --- |
| Windows | `.\gradlew.bat :app:assembleDebug` |
| macOS / Linux | `./gradlew :app:assembleDebug` |

产物位于 `app/build/outputs/apk/debug/app-debug.apk`（详见 [构建环境](docs/dependencies.md)）。

</details>

<a name="features"></a>

## ✨ 核心功能

| 场景 | 主要能力 |
| --- | --- |
| **📱 手机独立使用**<br>（「声音」页） | • **单应用切换输出**：指定应用走蓝牙耳机、蓝牙音箱、有线/USB 或扬声器，其余应用不受影响<br>• **多设备同时播放**：保留原输出并同步转发到额外设备（支持多选），单独调节「捕获音量」<br>• **快捷控制**：固定常用应用一键切设备、首页迷你播放器切歌，并在「音频设备」试听确认输出 |
| **🖥️ 连接电脑**<br>（「电脑」页） | • **双向共享声音**：用电脑耳机听手机声音（整机或指定应用，可调「发送音量」；搭配 Windows 2.10 Full 时电脑端可在 1–32 个应用间动态切换采集目标，Windows 2.02 正式版仍支持常规共享），或用手机听电脑声音<br>• **投屏与授权复用**：Android 14+ 直接系统授权确认（跳过投送范围选择器），同一电脑连接内投屏、整机声音与指定应用声音可复用同一次投影授权并行或切换；纯音频共享不采集画面<br>• **局域网免调试**：8 位码配对后无需开启无线调试，回到同一局域网自动重连 |
| **⚡ 快捷与个性化**<br>（「设置」页） | • **悬浮球与通知栏**：悬浮球原地切输出/调音量/处理电脑请求；展开通知栏一键听传声、投屏或按 10% 步进调第二路音量<br>• **开机自启与音量自动化**：可开启开机自启动，以便开机后恢复接收连接或悬浮球；蓝牙/有线耳机插拔时自动调整媒体音量（如拔下耳机自动降至 20%）<br>• **多语言与维护**：5 种主题色（新增极光青）、9 种语言（含跟随系统）、应用内检查更新、支持项目入口与导出诊断日志 |

<p align="center">
  <a href="docs/images/floating-ball-v1.2.png"><img src="docs/images/floating-ball-v1.2.png" width="480" alt="SonicRoute v1.2 悬浮球快捷面板：悬浮在桌面原地切换声音与电脑、调节音量与快捷应用"></a><br>
  <sub>v1.2 悬浮球快捷面板：可在任意界面原地调节音量、切换快捷应用或管理电脑连接</sub>
</p>

<a name="permissions"></a>

## 🔐 权限说明

大部分日常与电脑互联功能无需 Root 或 Shizuku：

| 使用场景 | 所需权限 | 说明 |
| --- | --- | --- |
| 电脑配对、听电脑声音、媒体音量、音量自动化 | **普通权限** | 安装即用 |
| 手机传声给电脑、手机投屏到电脑 | **普通权限 + 系统投影授权** | 授权绑定当前电脑连接，同一连接内投屏与声音共享可复用授权；Android 14+ 跳过投送范围选择器 |
| 悬浮球快捷面板 | **显示在其他应用上层** | 可选，在「设置 → 悬浮球」开启 |
| 第三方应用切输出 / 多设备同时播放 | **Shizuku 或直接 Root** | 在「声音」页顶部切换（Shizuku 需自行安装启动）；同时播放还需来源应用允许捕获 |

详情见 [权限与兼容性](docs/permissions.md) · [手机本机输出说明](docs/native-app-routing.md)。

<a name="pair"></a>

## 🔗 连接电脑（3 步配对）

1. **接入同一局域网**：手机打开「电脑」页点「配对电脑」（已有配对记录则展开「配对管理 → 配对新电脑」）。
2. **电脑端查找手机**：在 **Windows Full 版**打开「设备 → 连接设备 → Android」，查找并选中本机名称。
3. **核对 8 位验证码**：确认两端 **8 位数字**一致并分别点击确认，配对后保持「接收」开启即可自动重连。

> [!TIP]
> **App 连接 vs ADB 连接**：App 连接免开无线调试，Windows 会按播放应用显示图标（Windows 2.00+ Full 可开启「智能音量」）。如需在电脑端使用**独立应用虚拟屏、按应用设智能音量、传文件或剪贴板同步**，可在 Windows Full 同时绑定 USB / 无线调试（ADB），两种方式可共存。[Windows 互联说明](https://github.com/kunkunkunQoQ/SonicRoute/blob/master/docs/sonicroute-windows-android.md)

<a name="faq"></a>

## ❓ 常见问题

**为什么「在电脑播放手机声音」会弹出系统录屏/投放窗口？**

共享手机声音或投屏依赖 Android 系统投影授权。Android 14+ 直接弹出系统授权确认（跳过投送范围选择器，不支持的机型自动回退标准选择），Android 10–13 为整屏授权。授权绑定当前电脑连接，同一连接内可复用；部分应用会主动禁止捕获声音。[声音共享说明](docs/media-transport.md)

**三个音量滑块分别控制什么？**

- **手机媒体音量**（「声音」页顶部）：手机系统媒体音量。
- **捕获音量**（同时播放卡片 / 通知栏）：第二路本地输出设备的音量。
- **发送音量**（「电脑」页）：发送到电脑端的音量。
- 单应用原生独立音量视系统支持而定（如小米「声音助手」）。

**直接 Root 连续播放会超时中断吗？**

不会。播放期间会自动复核授权，有效则保持当前输出与音量（Root 管理器若设为「每次询问」可能会弹窗）。[本机输出说明](docs/native-app-routing.md)

**App 投屏和电脑版 ADB 虚拟屏有什么区别？**

App 投屏使用 Android 系统投影做整屏镜像（Android 14+ 跳过投送范围选择器），并与同一连接内的声音共享复用授权；如需在电脑创建独立虚拟屏并键鼠操作，请在 Windows Full 绑定 ADB。[屏幕共享说明](docs/screen-transport.md)

## 📚 文档与反馈

| 主题 | 文档 |
| --- | --- |
| 本机音频与权限 | [本机应用输出](docs/native-app-routing.md) · [权限与兼容性](docs/permissions.md) |
| 电脑互联与协议 | [配对协议](docs/protocol.md) · [声音共享](docs/media-transport.md) · [屏幕共享](docs/screen-transport.md) · [Windows 互联说明](https://github.com/kunkunkunQoQ/SonicRoute/blob/master/docs/sonicroute-windows-android.md) |
| 实测与开发 | [工程架构](docs/architecture.md) · [构建依赖](docs/dependencies.md) · [v1.0 历史实测基线](docs/verified-handoff-20261128.md) · [立项阶段路线图（历史）](docs/roadmap.md) |

反馈问题请前往 [Issues](https://github.com/kunkunkunQoQ/SonicRoute-App/issues)，附带**手机型号、Android 版本**及问题所在页面（「声音」/「电脑」）；必要时可在「设置 → 关于」导出诊断日志（`SonicRoute-Android-compatibility.txt`）。

<a name="support"></a>

## 💖 支持与许可

SonicRoute 的安卓版与 [Windows 电脑版](https://github.com/kunkunkunQoQ/SonicRoute)均免费开源。如果它帮到了你，欢迎点个 Star ⭐，或通过 [爱发电](https://afdian.com/a/koukou021) 请作者喝杯咖啡。

采用 **GNU 通用公共许可证第 3 版（GPL-3.0）**，详见 [LICENSE](LICENSE)。
