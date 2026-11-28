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

用户在手机端发起声音共享，选定已连接的电脑，并同意当次录音和系统投影授权。Android 14 及以上由 Android 显示共享选择器。普通应用取得的 MediaProjection 公共回调提供内容尺寸、可见性及停止事件，不能据此识别所选应用的包名或 UID。SonicRoute 识别到明确的单应用或整机范围后才公布相应能力。如果当前系统和权限不能核实范围，手机会要求用户明确选择声音来源。在该状态下，电脑看不到可启动的声音能力。Android 10 至 13 的系统投影仅提供整个显示屏。[Android 画面共享](https://developer.android.com/media/grow/media-projection) · [MediaProjection.Callback](https://developer.android.com/reference/android/media/projection/MediaProjection.Callback)

| 手机已确认的声音来源 | 绑定会话获得的能力和作用域 | `audio.capture.start` 的来源字段 |
| --- | --- | --- |
| 单个可核验的应用 | `audio.capture.app`，`other_app:<package>` | `appKey` 为确切包名 |
| 所有允许录制的媒体声音 | `audio.capture.device`，`device_media` | `scope` 为 `device_media` |
| 范围未知、已取消或授权已撤回 | 两项均不可用 | 启动请求失败 |

逐包授权保存包名、唯一 UID、签名和更新时间，打开录音前复核，用 `addMatchingUid` 限定来源。整机媒体授权排除 SonicRoute 自身 UID。两条路径都受同一 Android 用户、音轨用途及来源应用捕获策略限制，手机继续播放。受保护的来源可能只产生静音数据。Windows 的本地输出选择、音量与电平属于接收端。[Android 播放捕获](https://developer.android.com/media/platform/av-capture)

本次授权的声音来源确定后，手机「电脑」页显示「发送音量」。每次新授权从 100% 开始。滑块在 0–100% 内调节手机送出的双声道 PCM，0% 输出静音。手机在媒体包成功写入连接后确认显示值。结束共享后该设置随授权释放，旧操作无法更改下一次共享。源应用、手机系统和电脑的播放音量各自保留。SRAP 数据包格式与已有接收端兼容。

手机将一项授权绑定到选定电脑的公钥和当前 mTLS 会话。其他电脑及同一电脑的新连接均需本机重新授权。可用项带 `limits.pcm=s16le-48000-stereo-v1`、`limits.mode=playback_capture` 和随授权更换的 `limits.grant`。手机主动请求 Windows 接收时还带 `limits.autoplay=pc_output_v1`。Windows 只为带有效授权代号的这次请求自动启动一次。缺少该标记的已授权源继续支持手动打开。新电脑仍可接收旧手机明确授权的应用声音。只支持逐包能力的旧电脑可使用新手机的逐包授权，遇到仅整机授权时没有可启动的逐包来源。电脑收到两项同时可用的矛盾声明时拒绝启动。[声音授权黄金样本](protocol-fixtures/srap-capture-v1.txt)

* 两种启动请求均要求 `encoding=s16le-48000-stereo-v1` 和 `keepPhoneAudio=true`，并且只能带表中对应的一项来源字段。手机创建并启动 AudioRecord 后回复 `{streamId,encoding,credit:4}`，流号采用 Android 分配的偶数。
* Windows 建立对应 DATA 接收器后发送 `audio.capture.credit {streamId,consumedPackets:0}` 开始取音。每个数据包复用同一 PCM 固定向量。每个方向的序号和帧位置独立从零开始。Windows 回报已经写入本机 PCM 源的累计包数，手机回复两字段的实值。DATA 与额度回复可交错，序号严格递增，待消费数据最多四包。
* 授权后 90 秒内等待接收方启动，已开流后八秒没有消费进展时中止。Windows 使用 `stream.stop` 或 `cancel{streamId}`，手机撤回发送 `stream.canceled`。断开连接、撤销投影或结束共享会释放 AudioRecord、投影和对应的前台服务类型。[Android 投影生命周期](https://developer.android.com/media/grow/media-projection)
