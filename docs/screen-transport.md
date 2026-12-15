# 手机画面共享

手机在「电脑」页或悬浮面板点投屏，或由电脑端直接发起投屏请求。只有一台在线电脑时直接打开 Android 系统授权确认框，多台时先指定接收电脑。Android 14 及以上使用 `MediaProjectionConfig.createConfigForDefaultDisplay()` 默认投送整个默认屏幕，跳过系统投送范围选择器，仅保留系统强制授权确认（API 29–33 或不支持该配置的 OEM ROM 自动降级为标准 `createScreenCaptureIntent()`）。授权绑定所选电脑当前的 mTLS 会话，投屏仅申请投影授权，不再额外弹窗索要录音权限。Windows 2.10 Full 及后续版本自动打开既有 Native 视频窗口，也可在设备行或快捷入口发起同一个流程；Windows v2.02 正式版仍兼容常规投屏。系统保护的窗口遵循 Android 录制策略。[Android 画面共享](https://developer.android.com/media/grow/media-projection)

手机在同意后由统一的 `SharedProjectionSession` 启用 `mediaProjection` 前台服务。投屏与声音共享共享同一底层投影会话：在授权有效且系统允许的情况下，两者可并行运行或在投屏、全部音频、指定应用音频之间切换而无需重复系统授权。`VirtualDisplay` 仅在真正启动画面编码时按需创建（纯音频共享绝不创建 `VirtualDisplay`）；由于 Android 14+ 禁止对同一 `MediaProjection` 多次调用 `createVirtualDisplay()`，停止投屏但投影仍需复用（例如音频仍在共享或处于 60 秒空闲复用窗内）时，会解绑编码器 `Surface` 并停泊既有 `VirtualDisplay`，再次开启投屏时直接 `resize` + `setSurface` 复用；若个别 ROM 拒绝复用，则自动标记降级并回退到重新授权。未打开查看器或双端均停止后 60 秒内自动释放投影；系统 `onStop()` 撤销、手机端显式停止、LAN 停用、对端撤销或会话结束时立即彻底释放。重新连接需要新的系统授权。Windows 在首帧实际呈现后显示窗口；20 秒仍未呈现则结束本次打开。

## 协议

现有 SRAP 会话发布 `display.mirror`，范围为 `one_projection`，可用时 `limits` 包括字符串 `codec=h264`、`maxUnit=1048576`、`reusable=1` 和授权代号 `grant`（按当前画面代次生成，不在流活跃期间变更 limits）。其他会话收到 `needs_authorization`。每次操作检查配对状态、具体会话、公钥、后端代次和本次授权。授权与 DATA 不带画面输入能力。

| 操作 | 参数 | 完成回执 |
| --- | --- | --- |
| `display.start` | `{codec:"h264"}` | `{streamId,width,height,codec:"h264"}`。手机分配本会话唯一的非零偶数流号；同一有效投影复用重启画面时会颁发新的 `grant` 代次。 |
| `display.next` | `{streamId,seq}`。从 0 开始逐帧递增，每次只有一个待处理请求。 | 先发一个或多个同一流号的 DATA，再回 `{streamId,seq,size,ptsUs,config,key}`。最后两个字段均为布尔值。 |
| `stream.stop` | `{streamId}` | `{streamId,stopped}`。停止后不再发送该流的数据。标准 `cancel` 也可按请求或流号结束。 |

每个访问单元为 H.264 Annex B，DATA 块上限 32 KiB，单元上限 1 MiB。配置单元含 SPS/PPS，上限 64 KiB；其后的第一个画面是关键帧。电脑先注册流号再发送 `display.next`，收到完整单元并解码后才请求下一帧。手机在编码回调交付画面时唤醒发送线程。静止画面的等待可以持续到取消。手机只缓存至多四个待发单元、编码配置和当前发送中的单元。慢速接收方积压时，手机丢弃待发预测帧并请求关键帧恢复。电脑放弃请求下一帧时，手机在约 30 至 60 秒回收停滞的会话。

编码固定画布保持授权时的显示比例，长边至多 1280，短边至多 720，16 像素对齐，目标 20 fps / 2 Mbit/s。Android 根据系统能力把应用窗口、旋转后的内容缩放到画布。重新授权可以按当前方向创建画布。Windows 通过 Media Foundation 解码、D3D11 显示硬件或软件 NV12 输出，窗口缩放保留画面比例。[Android MediaProjection](https://developer.android.com/media/grow/media-projection)

## 独立应用窗口与输入

目前随安装包交付的 SRAP 画面范围由 Android 系统捕获窗口决定。MediaProjection 回调提供尺寸、可见性和停止通知，没有提供可用于输入派发的目标应用 UID 与独立显示所有权。服务把 `display.virtual` 和 `display.input` 报告为 `unsupported`。Windows 共享窗口只绑定关闭、绘制和缩放回调。[MediaProjection.Callback](https://developer.android.com/reference/android/media/projection/MediaProjection.Callback)

Android 的跨设备独立应用、虚拟键盘和触摸设备方案依赖 OEM 预装特权应用取得 `COMPANION_DEVICE_APP_STREAMING` 角色。普通应用自己创建的私有显示还有 Activity 嵌入与启动限制。Shizuku 或 Root 音频后端的就绪读数不构成该角色、目标窗口或每次输入的 UID 证明。[Android 应用流式传输](https://source.android.com/docs/core/permissions/app-streaming) [独立显示活动启动规则](https://source.android.com/docs/core/display/multi_display/activity-launch)

Windows Full 的已授权 ADB 功能使用工程自己的 `VirtualDisplaySource` 创建独立显示，`OwnedAppMonitor` 监听目标应用任务，既有 Native 应用窗口提供键鼠和触摸。此 helper 的输入接口只指定显示号，任务变化又由异步回调合并，不能复用为具有逐次 UID 约束的 SRAP 输入端口。已完成双端签名绑定的档案在同机 ADB 真实在线时提供「切换到 ADB 以使用独立应用窗口」；切换会结束当前 App 共享，打开独立窗口使用已有 ADB 页面。App 单通道、ADB 身份冲突、ADB 已离线或信任撤销时隐藏入口。

## 可复跑检查

Android 的 `:core:checkSrapDisplay` 验证会话隔离、偶数流、无内容时等待、跨块顺序、慢接收方的关键帧恢复和取消。Windows 的 `AndroidAudioChecks --srap-screen-frames` 验证有界分块和帧格式。Windows 的 `AndroidAudioChecks --srap-live-screen <配对目录>` 复用已配对连接，等待手机本机授权，打开正式解码窗口、读取实际呈现尺寸和帧数，关闭窗口后检查系统授权状态及 mTLS 会话。硬件通过以该运行输出和实际观察到的画面为准。
