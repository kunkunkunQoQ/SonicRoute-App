# SRAP 1.0 可选音频与媒体会话扩展

音频与媒体操作沿用已认证 TLS 连接、16 字节帧头、能力修订及原请求 ID。电脑按当前会话的能力表区分测试音、双向 PCM 及媒体控制。只声明测试音的旧手机继续使用原流程。

## 电脑 PCM 播放到手机

手机通过 `audio.play` 的 `scope=owned_track`、`limits.pcm=s16le-48000-stereo-v1` 声明接收能力。电脑向 `audio.play.start` 提交奇数 `streamId`、`targetKey` 和同值的 `encoding`。成功响应回显编码和流 ID，并给出 `credit=4`。省略编码沿用 2A 自有测试音语义。新客户端在发送第一份音频前核对响应。每个接收器同时接收一路电脑音轨。

| DATA 负载偏移 | 含义 |
| --- | --- |
| 0–3 | 大端无符号包序号，从 0 开始并逐包加 1 |
| 4–11 | 大端无符号起始采样帧位置，从 0 开始并按上一包的立体声帧数递增 |
| 12 起 | 1–960 个 48 kHz 立体声帧，每帧左、右各 16 位有符号小端样本 |

负载长 16–3852 字节。每个包必须属于当前会话协商的流。手机在整包写入 AudioTrack 后发 `audio.credit {streamId, nextSeq}`，其中 `nextSeq` 是累计写入的包数。允许合并通知。电脑的已发送包数最多超出该值 4，等待额度的写入随会话或流结束取消。两个固定 DATA 向量包含静音、带符号样本和连续的采样帧位置。[PCM 黄金向量](protocol-fixtures/srap-pcm-v1.txt)

显式输出以 `audio.route.set` 和 `audio.routed` 对实际硬件的回读为准。手机用静音填充启动 AudioTrack，让电脑先确认输出。输入包、AudioTrack 写入和硬件听音是三种不同证据。失败、撤权或失去目标时应用释放所属流。正常停止使用 `stream.stop {streamId}`，回读 `{streamId,stopped}`，取消可用原 SRAP `cancel`。

### 从手机或电脑开始播放

Windows 与已配对手机建立双向认证连接后，通过 `audio.listen.offer {state}` 告知手机能否收听。电脑和手机都支持当前播放方式时返回 `available`，不支持时返回 `unsupported`。电脑以前配对过的手机也可直接使用。旧版电脑发送 `needs_authorization` 时，手机仍会显示该版本所需的确认步骤。

用户在手机点「在手机播放电脑声音」时，手机为这一次播放生成随机请求号，仅通过选中电脑的当前会话公布在 `audio.play.limits.pcListenRequest`。Windows 核验请求、手机播放能力和实际输出，再开始采集。配对或回到同一网络只恢复连接，收听需要新的播放操作。

用户也可以直接在 Windows 的手机工具中启动。手机声明 `audio.play.limits.pcListenInitiate=1` 后，Windows 可发 `audio.listen.request {request}`，`request` 为 32 位小写十六进制随机数。手机校验能力、修订和当前会话，接受时回应 `{request,state:"requested"}`。Windows 同时核对回显和这条连接随后公布的同一 `pcListenRequest` 才会启动。每个请求只对应这次播放。采用较早协议的对端沿用原有 PCM 播放。

音轨仍通过 `audio.play.start` 启动。手机向 AudioTrack 写入首批数据后才进入播放状态。任一端停止、撤销或断开连接会清理当前请求和所属流。`audio.listen.status {request,state}` 允许 `declined`、`failed`、`stopped`；迟到的旧请求不能结束新流。

## 手机媒体会话

用户在手机系统授予媒体会话访问，并在 SonicRoute 设置开启电脑媒体共享后，手机可声明 `media.control`、`scope=active_media`。本地授权和共享开关均由手机用户管理。

- `media.get {}` 返回 `{players:[...],truncated}`，最多 16 个会话。每项有 `sessionKey,package,title,artist,playing,actions,position,duration,speed`。位置和时长单位为毫秒，动作位与 Android PlaybackState 一致。临时 UUID 只标识此次观察到的播放器实例。
- 手机声明 `limits.packageState="1"` 时，可用 `media.get {packageName,fields:"state"}` 单次读取指定包。包名完整、区分大小写，每段以 ASCII 字母开头，仅包含字母、数字或下划线，以点分隔。恰好一个活动会话时只回 `{packageName,playing}`，其中 `playing` 取自该系统 MediaController 的播放状态。无匹配或无状态返回 `target_unavailable`，多个会话返回 `busy`。此请求与 `watchId` 互斥，标题、作者、会话键和其他包均不进入回执。查询复核与完整媒体列表相同的手机共享开关、通知访问和受信会话。
- Kotlin 和 Windows 共用播放和暂停两条固定的单包状态请求与结果。[单包媒体样本](protocol-fixtures/srap-media-state-v1.txt)
- `media.get {watchId}` 在读取时订阅无正文的 `media.changed` 事件；收到通知后用普通读取更新。watchId 使用小写 UUID，每条受信连接最多 8 个，重复注册同一 ID 幂等。关闭视图调用 `media.unwatch {watchId}`。断开、撤销共享或权限失效会清理订阅。
- `media.control {sessionKey,action,position?}` 仅接受 play、pause、next、previous、seek。只有 seek 可带 position。手机按本次可见的令牌和动作位校验，最多处理一条在途远端命令/连接。确认后的响应为 `{player:实际快照}`。拒绝、过期、超时、无法核实则返回对应错误。取消按原请求 ID 处理。媒体指令不使用自动重试。
# 手机媒体声音到 Windows

系统音量沿用 SRAP 的 `volume.device`。设备声明 `limits.indexWrite="1"` 时，`volume.set {scope:"system_media",streamIndex:N}` 可写真实系统档位，成功回应带有平台重新读取的 `streamIndex/minIndex/maxIndex/percent`。`percent` 与 `streamIndex` 必须且只能提供一个，未扩展的对端继续使用百分比。可选 `isMuted` 表示系统对 STREAM_MUSIC 的实际静音状态。

用户在手机端或电脑端发起声音共享（或复用同一受信会话中已有效的投影授权）。Android 14 及以上通过 `MediaProjectionConfig.createConfigForDefaultDisplay()` 请求投影授权（API 29–33 及不支持该配置的 ROM 自动降级到默认 `createScreenCaptureIntent()`），跳过系统投送范围选择器，仅保留系统强制的授权确认（及尚未授予时的 `RECORD_AUDIO` 权限）。纯音频共享不创建 `VirtualDisplay` 或画面采集链路。授权统一由 `SharedProjectionSession` 绑定当前 `(session, peer)` 管理：在授权有效且系统允许时，投屏、全部音频与指定应用音频之间可并行或无缝切换，无需重复弹窗授权；Android 1.4 可在「电脑」页配置「共享授权复用时长」（本次连接会话有效 / 停播后 15 分钟 / 停播后 1 分钟；默认按原行为在停止或空闲窗口结束时释放），并可随时点「撤销共享授权」或随显式停止、系统 `onStop()`、断线、撤销对端而释放。[Android 画面共享](https://developer.android.com/media/grow/media-projection) · [MediaProjection.Callback](https://developer.android.com/reference/android/media/projection/MediaProjection.Callback)

| 声音来源模式 | 绑定会话公布的能力与限制 | `audio.capture.start` 来源字段 |
| --- | --- | --- |
| 整机媒体或动态指定应用（1–32 个） | `audio.capture.device`（`scope=device_media`，`limits.targets=dynamic_multi_v1`，`limits.reusable=1`）；`audio.capture.app` 保持 `needs_authorization` 以兼容旧版 Windows `v2.02` | `scope:"device_media"`、`appKey:"<pkg>"` 或 `appKeys:["<pkg>",...]`（三选一） |
| 历史单包授权兼容路径 | `audio.capture.app`（`other_app:<package>`） | `appKey` 为确切包名 |
| 未授权、已取消或授权已撤回 | 两项均不可用 | 启动请求失败 |

Windows 2.10+ Full（含 2.11）支持由电脑端动态切换、添加或移出多应用采集目标，并在 `sharing.request` 中携带目标模式或应用列表；Windows v2.02 正式版继续使用 `audio.capture.app` / `audio.capture.device` 的常规兼容共享路径。

指定应用音频通过 `AudioPlaybackCaptureConfiguration.Builder.addMatchingUid()` 实现（支持 1–32 个同用户、非自身、非 Shell 的已安装应用，每次打开与切换均重新校验包名、UID 与签名）；整机媒体模式排除 SonicRoute 自身与 Shell UID（遵循 Android API 不混用 `addMatchingUid` 与 `excludeUid` 的约束）。运行中可通过电脑端动态切换、添加或移除目标应用，手机端原地原子热切换 `AudioRecord`，保持流号、PCM 包序号、采样帧位置及发送音量连续，不中断 SRAP 音频流；如目标应用被卸载，动态收窄列表并在清空时干净停止。两条路径都受同一 Android 用户、音轨用途及来源应用捕获策略限制，手机继续播放，受保护来源可能只产生静音数据。[Android 播放捕获](https://developer.android.com/media/platform/av-capture)

授权生效后，手机「电脑」页显示「发送音量」以及可选的运行时目标调整入口（不在授权后强制弹窗）。发送音量每次新授权从 100% 开始，在 0–100% 内调节手机送出的双声道 PCM，0% 输出静音，并随授权释放重置。源应用、手机系统和电脑的播放音量各自保留。SRAP 数据包格式与已有接收端兼容。

手机将投影与录音授权严格绑定到选定电脑的公钥和当前 mTLS 会话，其他电脑及同一电脑的新连接均需重新授权。可用项带 `limits.pcm=s16le-48000-stereo-v1`、`limits.mode=playback_capture`、`limits.grant=<id>`、`limits.targets=dynamic_multi_v1`、`limits.reusable=1`；手机主动发起时另带 `limits.autoplay=pc_output_v1`。`sharing.prompt` 另声明 `limits.targets=1`，允许电脑端通过 `sharing.request {kind:"audio", mode?:"device_media"|"apps", appKeys?:[...]}` 直接携带初始采集目标（拒绝原始 `uid` 参数）；若当前会话已有可复用投影且具备录音权限，手机零弹窗直接就绪。[声音授权黄金样本](protocol-fixtures/srap-capture-v1.txt)

* `audio.capture.start` 要求 `encoding=s16le-48000-stereo-v1` 和 `keepPhoneAudio=true`，来源字段仅允许 `scope:"device_media"`、`appKey` 或 `appKeys` 之一。手机创建并启动 `AudioRecord` 后回复 `{streamId,encoding,credit:4}`，流号采用 Android 分配的偶数。
* 动态目标控制：`audio.capture.targets.get {}` 返回 `{mode:"device_media"|"apps", appKeys:[...], streamId?}`；`audio.capture.targets.set {mode, action?:"replace"|"add"|"remove", appKeys?:[...]}` 在授权有效期内热更新目标并返回实值；手机端变更或卸载剔除目标时推送事件 `audio.capture.targets.changed {mode, appKeys, streamId?}`。
* Windows 建立对应 DATA 接收器后发送 `audio.capture.credit {streamId,consumedPackets:0}` 开始取音。每个数据包复用同一 PCM 固定向量，序号严格递增，待消费数据最多四包。
* 授权后 90 秒内等待接收方启动，已开流后 8 秒没有消费进展时中止。Windows 使用 `stream.stop` 或 `cancel{streamId}`，手机撤回发送 `stream.canceled`。断开连接、撤销投影、失去录音权限或结束共享会释放 `AudioRecord`、投影和对应的前台服务类型。[Android 投影生命周期](https://developer.android.com/media/grow/media-projection)
