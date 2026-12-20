# 手机画面共享

手机在「电脑」页或悬浮面板点投屏，或由电脑端直接发起投屏请求。只有一台在线电脑时直接打开 Android 系统授权确认框，多台时先指定接收电脑。Android 14 及以上使用 `MediaProjectionConfig.createConfigForDefaultDisplay()` 默认投送整个默认屏幕，跳过系统投送范围选择器，仅保留系统强制授权确认（API 29–33 或不支持该配置的 OEM ROM 自动降级为标准 `createScreenCaptureIntent()`）。授权绑定所选电脑当前的 mTLS 会话，投屏仅申请投影授权，不再额外弹窗索要录音权限。Windows 2.10 Full 及后续版本自动打开既有 Native 视频窗口，也可在设备行或快捷入口发起同一个流程；Windows v2.02 正式版仍兼容常规投屏。系统保护的窗口遵循 Android 录制策略。[Android 画面共享](https://developer.android.com/media/grow/media-projection)

手机在同意后由统一的 `SharedProjectionSession` 启用 `mediaProjection` 前台服务。投屏与声音共享共享同一底层投影会话：在授权有效且系统允许的情况下，两者可并行运行或在投屏、全部音频、指定应用音频之间切换而无需重复系统授权。`VirtualDisplay` 仅在真正启动画面编码时按需创建（纯音频共享绝不创建 `VirtualDisplay`）；由于 Android 14+ 禁止对同一 `MediaProjection` 多次调用 `createVirtualDisplay()`，停止投屏但投影仍需复用（例如音频仍在共享或处于 60 秒空闲复用窗内）时，会解绑编码器 `Surface` 并停泊既有 `VirtualDisplay`，再次开启投屏时直接 `resize` + `setSurface` 复用；若个别 ROM 拒绝复用，则自动标记降级并回退到重新授权。未打开查看器或双端均停止后 60 秒内自动释放投影；系统 `onStop()` 撤销、手机端显式停止、LAN 停用、对端撤销或会话结束时立即彻底释放。重新连接需要新的系统授权。Windows 在首帧实际呈现后显示窗口；20 秒仍未呈现则结束本次打开。

## 协议

现有 SRAP 会话发布 `display.mirror`，范围为 `one_projection`，可用时 `limits` 包括字符串 `codec=h264`、`maxUnit=1048576`、`reusable=1`、`fpsMax=60`、`flow=credit_v1` 和授权代号 `grant`（按当前画面代次生成，不在流活跃期间变更 limits）。其他会话收到 `needs_authorization`。每次操作检查配对状态、具体会话、公钥、后端代次和本次授权。

| 操作 | 参数 | 完成回执 |
| --- | --- | --- |
| `display.start` | `{codec:"h264", flow?:"pull_v1"\|"credit_v1", maxFps?:15..60, bitRate?:500000..12000000, credit?:1..8}` | `{streamId,width,height,codec:"h264",flow?,credit?,displayWidth?,displayHeight?,rotation?}`。手机分配本会话唯一的非零偶数流号；旧客户端仅传 `{codec:"h264"}` 时沿用 `display.next` 拉帧模式。 |
| `display.next` | `{streamId,seq}`（仅 `pull_v1` 模式）。从 0 开始逐帧递增，每次只有一个待处理请求。 | 先发一个或多个同一流号的 DATA，再回 `{streamId,seq,size,ptsUs,config,key}`。最后两个字段均为布尔值。 |
| `display.credit` | `{streamId,consumedFrames}`（仅 `credit_v1` 模式）。客户端先注册 DATA 监听再发 `consumedFrames=0` 启动推帧，解码后增量补充信用窗口。 | `{streamId,consumedFrames}`。服务端在窗口未满时连续推送偶数流 DATA 块并紧随服务端事件 `display.frame`。 |
| `stream.stop` | `{streamId}` | `{streamId,stopped}`。停止后不再发送该流的数据，并自动撤销绑定该画面的远程输入流。标准 `cancel` 也可按请求或流号结束。 |

每个访问单元为 H.264 Annex B，DATA 块上限 32 KiB，单元上限 1 MiB。配置单元含 SPS/PPS，上限 64 KiB；其后的第一个画面是关键帧。电脑先注册流号再发送 `display.next`，收到完整单元并解码后才请求下一帧。手机在编码回调交付画面时唤醒发送线程。静止画面的等待可以持续到取消。手机只缓存至多四个待发单元、编码配置和当前发送中的单元。慢速接收方积压时，手机丢弃待发预测帧并请求关键帧恢复。电脑放弃请求下一帧时，手机在约 30 至 60 秒回收停滞的会话。

编码固定画布保持授权时的显示比例，长边至多 1280，短边至多 720，16 像素对齐，目标 20 fps / 2 Mbit/s。Android 根据系统能力把应用窗口、旋转后的内容缩放到画布。重新授权可以按当前方向创建画布。Windows 通过 Media Foundation 解码、D3D11 显示硬件或软件 NV12 输出，窗口缩放保留画面比例。[Android MediaProjection](https://developer.android.com/media/grow/media-projection)

## 系统整屏操控（`display.input`）与独立应用窗口

App 连接方式的系统投屏支持 **整屏远程操控**（`display.input`，`scope="mirror_display"`），与单应用独立窗口严格区分：

- **本地强授权与双引擎自适应**：用户在手机「电脑」页开启一次「允许电脑操作屏幕」后，仅在当前已认证 mTLS 会话存在活跃 `display.mirror` 投屏流且与当前 `grant` 匹配时发布 `display.input = available`（`limits` 含 `engine=a11y|privileged`、`grant`、`proto=input_v1`、`keys=nav|full`、`wake=0|1`）。若手机已启用 Shizuku（Shell/Root）或直接 Root 且本机 `INJECT_EVENTS` 探针通过，自动使用原生 `InputManager` 高速多点触控与全键盘引擎；否则（或小米未开启安全设置被拒时）自动回退到零后台事件监听的 `RemoteControlAccessibilityService` 无障碍引擎（支持点击、长按、API 26+ 分段跟手拖动、双指缩放、滚轮、导航键与 `ACTION_SET_TEXT`/剪贴板粘贴文本输入）。
- **独立二进制输入流（`input_v1`）**：电脑端通过 `display.input.open({displayStreamId, inputStreamId, protocol:"input_v1"})` 绑定独立奇数流号，使用 SRAP `DATA` 帧传输归一化坐标（`0..65535`）的紧凑二进制指令（`TOUCH` / `SCROLL` / `NAV_ACTION` / `KEY_EVENT` / `TEXT_COMMIT` / `PINCH_GESTURE` / `POINTER_RESET`），避免与视频控制帧互相阻塞；手机端通过 500ms 卡键看门狗、锁屏自动暂停、旋转自动释放指针与常驻通知一键 `[停止操控]` 保障安全。未开启操控时支持 `display.input.prompt` 在手机端发出引导横幅。
- **独立应用虚拟屏边界**：跨应用独立虚拟屏多开（`display.virtual`）在无 ADB 下仍依赖 OEM 特权角色 `COMPANION_DEVICE_APP_STREAMING`，故 `display.virtual` 维持 `unsupported`。已完成双端签名绑定的档案在同机 ADB 真实在线时继续提供「切换到 ADB 以使用独立应用窗口」。[MediaProjection.Callback](https://developer.android.com/reference/android/media/projection/MediaProjection.Callback) · [Android 应用流式传输](https://source.android.com/docs/core/permissions/app-streaming)

## 可复跑检查

Android 的 `:core:checkSrapDisplay` 验证会话隔离、偶数流、无内容时等待、跨块顺序、慢接收方的关键帧恢复和取消。Windows 的 `AndroidAudioChecks --srap-screen-frames` 验证有界分块和帧格式。Windows 的 `AndroidAudioChecks --srap-live-screen <配对目录>` 复用已配对连接，等待手机本机授权，打开正式解码窗口、读取实际呈现尺寸和帧数，关闭窗口后检查系统授权状态及 mTLS 会话。硬件通过以该运行输出和实际观察到的画面为准。
