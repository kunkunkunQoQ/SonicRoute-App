# 手机本机应用音频输出

「声音」页顶部可选择普通权限、Shizuku Shell、Shizuku Root 或直接 Root。用「快捷应用 → 添加」固定播放器。展开正在播放的应用，点耳机或扬声器即可切换。操作过程中可以取消，切换完成后可点「恢复输出」。收起该行后播放会继续。如果要让其余应用使用扬声器，先将手机的系统媒体输出设为扬声器。应用列表在本机按添加顺序保存，包含 Android 用户和安装签名。应用卸载或更换签名后，原快捷入口可以移除。同一 UID 下有多个包时仍能打开应用，路由保持禁用。

在「声音 → 应用输出」搜索并选择应用。SonicRoute 读取它正在使用的物理输出；点一个设备即开始切换。视频在后台暂停时，可以点「打开」返回该应用继续播放。系统确认输出后才会勾选设备。「更多选项」显示请求目标和切换前后的设备 ID。「恢复输出」释放本次策略并复核仍在播放的轨道。拔出设备、目标包移除或权限后端停止时会清理这次操作。

普通权限可管理 SonicRoute 自己的音轨。要给第三方应用单独换设备，在手机选择并授权 Shizuku Shell、Shizuku Root 或直接 Root。服务校验实际权限 `MODIFY_AUDIO_ROUTING`、当前用户下包名与签名对应的唯一 UID，以及设备 ID、类型和地址。它先记录当前输出，再为选中 UID 的媒体音轨注册一个物理输出。界面勾选设备前，会核实该应用正在播放的媒体音轨，以及切换前同时播放且可观察的其他应用是否仍在原端口。缺少必要的读回证据或其他应用跟随切换时，会释放策略并提示原因。可点「检查当前输出」按需复查。蓝牙策略使用设备报告的实际原生类型。地址被 Android 隐去时，需要能与最初选中的同一端口交叉核实。[Android 播放器及设备读回](https://android.googlesource.com/platform/frameworks/base/+/master/media/java/android/media/AudioPlaybackConfiguration.java) · [AudioMix 设备选择](https://android.googlesource.com/platform/frameworks/base/+/master/media/java/android/media/audiopolicy/AudioMix.java#462)

输出列表来自手机当下可用的媒体设备，包括扬声器、听筒、A2DP、BLE 媒体耳机、有线与 USB 输出。仅提供通话通道的蓝牙 SCO 设备由 Android 通信路由管理。检测到通话或语音通信模式时会结束本地副本。Android 12 起可直接监听通信模式，旧系统在播放或路由事件中复查。[Android 通信设备接口](https://developer.android.com/reference/android/media/AudioManager#setCommunicationDevice(android.media.AudioDeviceInfo))

### 同时播放到另一个设备

展开快捷应用，或在「应用输出」选中应用，就能在设备旁点「同时播放」。已确认原应用当前输出、且只有一个其他可用设备时，按钮会显示目标名称，点一下就开始。多个候选设备或尚未核实当前输出时，先显示设备选择框。关闭选择框会保留原输出。「停止同时播放」只结束第二路。

服务用所选 UID 和媒体、游戏用途注册 `LOOP_BACK | RENDER` 混音，读取该混音允许捕获的音频，再用自有 `AudioTrack` 送到所选设备。源应用禁止捕获时会提示限制。只有在目标设备上读回播放轨道、写入非零采样且播放头已消费到该帧，面板才显示正在同时播放。设备断开、权限后端关闭或用户停止时会释放会话。实际听感和蓝牙延迟仍需通过物理设备确认。[Android 播放捕获](https://developer.android.com/media/platform/av-capture) · [Android 设备路由](https://developer.android.com/reference/android/media/AudioRouting)

Shizuku 的本地 AIDL 方法为 `applyCopyRoute`（事务 4），直接 Root 的本机私有管道使用 `COPY`（操作码 5）。副本确认回执 `copy_verified` 携带已核实的原物理端口及唯一的第二个端口。原生切换继续以 `verified` 表示原播放器已换到目标端口。两种操作均由本机界面发起。

正在播放的第二路可从快捷应用行或「应用输出」调整「捕获音量」。展开系统通知也能点「−」或「＋」直接调节，每次 10 个百分点，范围为 0–100%。静音前的音量可以一键恢复。这些操作仅改变本次第二路的音量。

私有接口 `setCopyGain` 校验当前副本、目标端口和命令序号。直接 Root 使用 `SET_COPY_GAIN`（6）和 `COPY_GAIN_APPLIED`（7）。服务在可复用的 PCM 缓冲区中应用增益，目标轨道的播放头消费相应帧后才更新显示。通知上的连续加减共用现有的在途命令和待处理目标，停止或更换副本后旧通知失效。

### 直接 Root 与本机偏好

直接 Root 通过已授权的系统 `su` 启动自带的固定 `app_process` 类。应用创建一次性本机 Unix socket，双方核对内核对端 UID、已安装 APK 的签名和单次质询。每个子进程只服务这次选定的应用与输出。

已经确认的原生输出和同时播放均可连续听歌。每经过 4 分 30 秒，辅助进程通过私有通道发送 `REQUEST_ROOT_CHECK`（8）和本次序号。应用以自己的身份新开一次 `su` 执行固定的 `/system/bin/id -u`。只有结果为 UID 0 才回复同一序号的 `ROOT_CHECK_PASSED`（9）。确认后继续使用原音轨及当前音量。授权被拒绝、检查超时，或五分钟窗口内未收到本次确认时，释放这次输出。停止、恢复、设备断开和切换后端各自触发清理。空闲时没有定时 Root 检查。选择「每次询问」的 Root 管理器可能在复核时提示授权。

「记住此应用与输出」在本机保存包名、安装签名、Android 用户 serial 及稳定的输出标识。内建听筒和扬声器要求设备类型唯一。蓝牙要求实际输出地址与已配对设备吻合，保存配对地址的摘要及设备类型。运行时重新求出包 UID 和硬件设备 ID。「本次授权期间使用首选项」监听该应用的播放及设备接入。在直接 Root 下，等待首选项开始播放的机会保留五分钟。已经确认的输出按上面的方式继续播放。进程重启后须在手机重新启用。

某些老播放器的 `AudioPlaybackConfiguration` 报 `USAGE_UNKNOWN`。服务按用户选中包的实际 UID、活动播放器及 session 做判断。如有真实 AudioFlinger 轨道，要求活动输出线程、`ST=3` 与可确认的实际用途。原生用途为 MEDIA 时匹配 UID 和 MEDIA。原生用途仍为 UNKNOWN 或只能由平台属性映射到 `STREAM_MUSIC` 时，策略还限定本次实际媒体 session。若框架无法提供设备 ID，可按该 session 的原生输出类型与唯一在场的物理设备交叉确认。已从混音器确认的基线须在结果处重新确认，歧义、拒权或缺少证据时释放策略。系统多设备策略的作用范围是音频 strategy，E5 的本机实验也没有从 UID loopback 得到可用 PCM。单应用原生多输出需另有同一轨道在多个物理设备同时播放的证据。[Android 组合设备路由](https://source.android.com/docs/core/audio/combined-audio-routing)

小米支持的系统版本可从面板打开系统「声音与振动」。在「声音助手」或「更多设置」启用分应用音量，由系统面板控制和显示数值。产品未取得厂商提供给第三方的可靠数值设置、回读及恢复接口。本机旧 E4 实测中 `PlayerProxy.setVolume` 连续衰减，回设 100% 无法恢复原增益，现行诊断仅读取接口存在性。[小米声音助手](https://www.mi.com/global/support/article/KA-08490/) · [小米分应用音量设置](https://www.mi.com/global/support/faq/details/KA-507167/)

## 验证

- Android 15 隔离模拟器连接独立 A2DP 接收端。单独安装的测试 APK 播放 440 Hz，另一 UID 下的对照音轨持续播放 960 Hz。通过正式首页将 440 Hz 应用从扬声器切到蓝牙再恢复，对照音轨全程留在扬声器。接收端实际解码出目标音。切到同时播放后，第二路在 100%、37%、静音、恢复 37% 四档的输出也由接收端核验。新版在实体耳机上的听感、延迟和厂商兼容性仍待单独验收。

- JVM 运行 `:core:checkNativeAppRouteEvidence`。覆盖原播放器身份、单/多设备读回、来源证明、严格字段、启动路径及恢复拒绝条件。
- Android 10/11 某些版本没有 Java 音轨设备或 session 接口。此时交叉核对系统音频策略中的活动客户端、UID、媒体用途、物理设备类型及地址。实际 Android 10 模拟器在测试源活动时回读了对应的 session 和扬声器。缺少可靠归属的样本会提示无法确认。
- 新增第二路播放的离线检查覆盖非零数据、部分写入、播放头消费以及原生切换和副本回执的区分。带外设的实机验收需要一个正在播放的第三方应用和两个不同输出，分别从原设备和第二个设备听到该应用，停止第二路后再次确认原设备继续播放。当前尚缺这项新版的实体蓝牙实听记录。
- 2026-11-28 小米 13、Shizuku Root、MT 管理器播放 WAV，独立 AudioService 和 AudioFlinger 三次确认同一活动播放器及 session 在 A2DP 端口 23887→听筒端口 2→A2DP 端口 23887。端口按当次枚举。原始读回和跨厂商权限审计保存在本地验收资料中。
- 真机使用获准的实际第三方播放器与不同的物理输出。记录切换前、切换后和恢复后相同 UID、播放器/会话及实际输出。可用系统 `media.audio_flinger` 的活动轨道及其输出线程交叉验证。历史波点音乐案例发生在 2026-11-07，当时的数值只属于那次观测，详见本地历史记录 E2（应用路由）和 E4（独立音量）。
- 运行 `gradlew.bat -ProuteFixture :routefixture:assembleDebug` 可生成独立测试音源 APK。默认的无声轨最长 90 秒，用来观察轨道生命周期。续播验收使用可随时停止的 440 Hz 音轨，最长 8 分钟。两种音轨都无需音频焦点、网络或录音权限。
