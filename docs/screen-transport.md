# 手机画面共享

手机在「电脑」页或悬浮面板点投屏，或由电脑端直接发起投屏请求。只有一台在线电脑时直接打开 Android 系统授权确认框，多台时先指定接收电脑。Android 14 及以上使用 `MediaProjectionConfig.createConfigForDefaultDisplay()` 默认投送整个默认屏幕，跳过系统投送范围选择器，仅保留系统强制授权确认（API 29–33 或不支持该配置的 OEM ROM 自动降级为标准 `createScreenCaptureIntent()`）。授权绑定所选电脑当前的 mTLS 会话，投屏仅申请投影授权，不再额外弹窗索要录音权限。Windows 2.10 Full 及后续版本自动打开既有 Native 视频窗口，也可在设备行或快捷入口发起同一个流程；Windows v2.02 正式版仍兼容常规投屏。系统保护的窗口遵循 Android 录制策略。[Android 画面共享](https://developer.android.com/media/grow/media-projection)

手机在同意后由统一的 `SharedProjectionSession` 启用 `mediaProjection` 前台服务。投屏与声音共享共享同一底层投影会话：在授权有效且系统允许的情况下，两者可并行运行或在投屏、全部音频、指定应用音频之间切换而无需重复系统授权。`VirtualDisplay` 仅在真正启动画面编码时按需创建（纯音频共享绝不创建 `VirtualDisplay`）；由于 Android 14+ 禁止对同一 `MediaProjection` 多次调用 `createVirtualDisplay()`，停止投屏但投影仍需复用（例如音频仍在共享或处于 60 秒空闲复用窗内）时，会解绑编码器 `Surface` 并停泊既有 `VirtualDisplay`，再次开启投屏时直接 `resize` + `setSurface` 复用；若个别 ROM 拒绝复用，则自动标记降级并回退到重新授权。未打开查看器或双端均停止后 60 秒内自动释放投影；系统 `onStop()` 撤销、手机端显式停止、LAN 停用、对端撤销或会话结束时立即彻底释放。重新连接需要新的系统授权。Windows 在首帧实际呈现后显示窗口；20 秒仍未呈现则结束本次打开。

## 协议

现有 SRAP 会话发布 `display.mirror`，范围为 `one_projection`。客户端按实际 `limits` 协商，旧客户端仍可使用 H.264 拉帧。当前手机端支持 `maxUnit=2097152`、`fpsMax=120`、`maxSide=1920`、`flow=credit_v1` 和 `flows=media_v2,credit_v1,pull_v1`。仅在双方均支持时选用 H.265。每次操作检查配对状态、具体会话、设备公钥和本次授权。其他会话收到 `needs_authorization`。

| 操作 | 参数 | 完成回执 |
| --- | --- | --- |
| `display.start` | 必填 `codec`，可选 `flow`、`maxFps`、`bitRate`、`maxSide`、`abr`、`credit`。仅在同时支持 `recover=1`、媒体直传和信用流时可传 `recover:true`。 | 返回会话唯一的非零偶数 `streamId`、实际宽高、编码和传输方式。媒体直传另返回短时单次 `mediaToken`。 |
| `display.recover` | `{streamId}`，限已协商恢复的媒体流 | 同一会话、同一流号返回 `flow=credit_v1`，电脑以 `display.credit` 的零计数启动。 |
| `display.timing` | `{streamId,lagUs}`，限 `timing=1`，积压范围 0 到 2,000,000 微秒 | 返回 `nowUs,encodeUs,queueUs,writeUs`。同时采集音频时附带 `audioId,audioFrame,audioUs`。 |
| `display.preset` | `{streamId,preset}`，限 `presets=1`，值为 `fast`、`balanced` 或 `hd` | 返回已接受的预设。实际输出由手机编码器、屏幕比例和带宽决定。 |
| `display.clipboard` | `{streamId,text?}`，限 `clipboard=foreground_text` | 省略文字时读取并返回 `text`，传入文字时写入并返回 `written=true`。 |
| `display.next` | `{streamId,seq}`（仅 `pull_v1` 模式）。从 0 开始逐帧递增，每次只有一个待处理请求。 | 先发一个或多个同一流号的 DATA，再回 `{streamId,seq,size,ptsUs,config,key}`。最后两个字段均为布尔值。 |
| `display.credit` | `{streamId,consumedFrames}`（仅 `credit_v1` 模式）。客户端先注册 DATA 监听再发 `consumedFrames=0` 启动推帧，解码后增量补充信用窗口。 | `{streamId,consumedFrames}`。服务端在窗口未满时连续推送偶数流 DATA 块并紧随服务端事件 `display.frame`。 |
| `stream.stop` | `{streamId}` | `{streamId,stopped}`。停止后不再发送该流的数据，并自动撤销绑定该画面的远程输入流。标准 `cancel` 也可按请求或流号结束。 |

媒体直传通过第二条双向认证的 TLS 连接发送 Annex B 单元，每包包含 8 字节时间戳和标志、4 字节长度及载荷。信用流和拉帧模式通过控制连接的 DATA 块传输，每块最多 32 KiB。画面配置单元后须跟关键帧。弱网时手机用新关键帧替换未发送的旧画面，电脑保留解码依赖并减少重复呈现。已协商恢复时，媒体写入失败后保留原流最多 8 秒等待接管。完整会话结束后，电脑只在 45 秒内同一档案和指纹重连时尝试重新请求一次，仍需手机确认。

## Windows 2.11+ 与 Android 1.4 投屏设置与菜单

在电脑「配置设备 → 传输规格」中选择低延迟游戏、高清影音或流畅省流，也可以自定义编码、码率和帧率。设置按手机保存，下次开流生效。未配置的 App 设备默认请求 6 Mbit/s、60 fps。媒体直传最高请求 25 Mbit/s，信用流最高请求 12 Mbit/s，实际输出取决于两端能力和带宽。手机保留 `display.preset` 供支持投屏中切换档位的客户端使用。

手机旋转时合并重复尺寸通知，电脑取消旧手势，按实际解码帧调整窗口。投屏时按帧触发耗时采样，通常每两秒一次。投屏窗口的「⋯」显示网络往返、解码调用和呈现提交耗时等分段指标。音画偏差按同一手机的时间戳及待播放样本估算，无法可靠比较时显示横线。

剪贴板默认关闭。投屏期间在手机「电脑」页开启本次纯文本读写，保持手机解锁且 SonicRoute 在前台有焦点，然后在电脑投屏菜单选择发送或读取。每次只传一段非空、无 NUL、UTF-8 最多 4096 字节的文字。关闭开关或结束投屏后失效。

## 系统整屏操控（`display.input`）与独立应用窗口

App 连接方式的系统投屏支持 **整屏远程操控**（`display.input`，`scope="mirror_display"`），与单应用独立窗口严格区分：

- **本地强授权与双引擎自适应**：用户在手机「电脑」页开启一次「允许电脑操作屏幕」后，仅在当前已认证 mTLS 会话存在活跃 `display.mirror` 投屏流且与当前 `grant` 匹配时发布 `display.input = available`（`limits` 含 `engine=a11y|privileged`、`grant`、`proto=input_v1`、`keys=nav|full`、`wake=0|1`）。若手机已启用 Shizuku（Shell/Root）或直接 Root 且本机 `INJECT_EVENTS` 探针通过，自动使用原生 `InputManager` 高速多点触控与全键盘引擎；否则（或小米未开启安全设置被拒时）自动回退到零后台事件监听的 `RemoteControlAccessibilityService` 无障碍引擎（支持点击、长按、API 26+ 分段跟手拖动、双指缩放、滚轮、导航键与 `ACTION_SET_TEXT`/剪贴板粘贴文本输入）。
- **独立二进制输入流（`input_v1`）**：电脑端通过 `display.input.open({displayStreamId, inputStreamId, protocol:"input_v1"})` 绑定独立奇数流号，使用 SRAP `DATA` 帧传输归一化坐标（`0..65535`）的紧凑二进制指令（`TOUCH` / `SCROLL` / `NAV_ACTION` / `KEY_EVENT` / `TEXT_COMMIT` / `PINCH_GESTURE` / `POINTER_RESET`），避免与视频控制帧互相阻塞；手机端通过 500ms 卡键看门狗、锁屏自动暂停、旋转自动释放指针与常驻通知一键 `[停止操控]` 保障安全。未开启操控时支持 `display.input.prompt` 在手机端发出引导横幅。
- **独立应用虚拟屏边界**：跨应用独立虚拟屏多开（`display.virtual`）在无 ADB 下仍依赖 OEM 特权角色 `COMPANION_DEVICE_APP_STREAMING`，故 `display.virtual` 维持 `unsupported`。已完成双端签名绑定的档案在同机 ADB 真实在线时继续提供「切换到 ADB 以使用独立应用窗口」。[MediaProjection.Callback](https://developer.android.com/reference/android/media/projection/MediaProjection.Callback) · [Android 应用流式传输](https://source.android.com/docs/core/permissions/app-streaming)

## 可复跑检查

Android 的 `:core:checkSrapDisplay` 验证会话隔离、偶数流、无内容时等待、跨块顺序、慢接收方的关键帧恢复和取消。Windows 的 `AndroidAudioChecks --srap-screen-frames` 验证有界分块和帧格式。Windows 的 `AndroidAudioChecks --srap-live-screen <配对目录>` 复用已配对连接，等待手机本机授权，打开正式解码窗口、读取实际呈现尺寸和帧数，关闭窗口后检查系统授权状态及 mTLS 会话。硬件通过以该运行输出和实际观察到的画面为准。
