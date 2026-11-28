# X08E 的 AirPlay 音频接收

在控制中心的音量区域开启 AirPlay。接收器默认关闭。设置可修改局域网显示名称，并单独配置开机自动启动。在 iPhone 或 iPad 控制中心选择 AirPlay 音频输出，在 macOS 的声音输出中选择接收器。连接双方需要位于可互访的局域网，访客网络的客户端隔离可能阻止发现和播放。

返回 MIUI Home、切换页面或删除卡片后，已开启的服务继续运行。可从控制中心或前台服务通知关闭。首页卡片选择器的「系统」分类提供 AirPlay 音乐卡片，可在有足够空间时调整为带封面、曲目信息和可用控制的尺寸。进度来自发送端的 RTP 进度报告。DACP 只连接当前 AirPlay 发送端。卡片将未确认的操作标为「试」，由用户点击后发送标准 GET 命令。成功响应会确认该操作，明确表示不支持时仅撤下该操作，认证拒绝时撤下当前会话的全部控制。状态查询与 OPTIONS 探测期间不会执行播放控制。播放状态仍来自音频接收和系统焦点。

接收能力为 AirPlay 音频的 RAOP/NTP 路径，采用 UxPlay 的会话处理和 Android 音频后端。LAN 内的设备均可发起连接。当前版本未提供经过验证的 PIN 认证，亦不包含视频镜像、视频播放、AirPlay 2 分组或多房间同步。

## 从源码构建

X08E 实机报告 Android 9（API 28）与 `armeabi-v7a,armeabi`。APK 包含 `armeabi-v7a`、`arm64-v8a` 与 `x86_64` 三种原生库。OpenSSL、libplist、Oboe 以及仅启用 ALAC/AAC 解码的 FFmpeg 从源码静态编译，链接进接收器。Oboe 使用 Android 公共音频后端。

- 需要 x86_64 Linux，Windows 开发机可使用默认 WSL 发行版。Linux 中安装 Bash、CMake 3.22 以上、Ninja、GNU Make、Perl、Python 3.12 以上、patch、flock。Gradle 和 Android SDK 仍按仓库项目配置使用，可运行于 Windows。
- 安装 Linux Android NDK `27.0.12077973`（r27）。默认路径为 `~/dormpanel-native/android-ndk-r27`。Linux 可设置 `DORMPANEL_AIRPLAY_NDK`，Windows 可通过 `WSLENV` 传入一个 Linux 路径。以 Windows 主机为例，可用 `wsl --exec bash -lc 'mkdir -p ~/dormpanel-native'` 创建缓存目录，再在 WSL 中解压官方 NDK。
- 运行 `./gradlew :app:assembleX08eTest` 或 Windows 的 `gradlew.bat :app:assembleX08eTest`。APK 的打包任务会生成对应 ABI 的原生库。首次构建需要下载锁定的源码。仅需编译 Kotlin 或运行 JVM 单元测试时，无需构建原生库。
- 如需单独编译 32 位库，可在仓库根目录运行 `bash app/src/main/airplay/build.sh app/build/generated/airplay/armeabi-v7a armeabi-v7a`。构建缓存默认位于 Linux 的 `~/dormpanel-native`，可用 `DORMPANEL_AIRPLAY_WORK` 指定。所有下载的源码归档均先验证 SHA-256。

[依赖锁](../app/src/main/airplay/sources.json) 包含确切提交、源码地址和 SHA-256。Android 接收器为 GPL-3.0，UxPlay 和随附的库遵循原项目许可证。DormPanel 的适配、上游源码锁及应用补丁的步骤均随该提交发布。APK 的 `assets/airplay/` 附带许可证和源码锁。分发 APK 时一并提供对应 DormPanel 提交和锁定的依赖源码。 [HomeView 源码清单](https://github.com/wegooo-cell/x08A-HomeView-Pro8/blob/HEAD/android-launcher/third_party/AirPlay-SOURCE.json) · [Android 接收器对应源码](https://github.com/jqssun/android-airplay-server/tree/a46cca0a6a1274e9e33c0e750f0f1c1eb1d881ea) · [UxPlay 对应源码](https://github.com/FDH2/UxPlay/tree/df67c212a433cf6dda3676dd40c097900d24e645)

## 定向验证

```shell
./gradlew :app:testDebugUnitTest --tests 'com.dormpanel.app.airplay.*'
./gradlew :app:assembleX08eTest :app:assembleX08eTestAndroidTest -Pdormpanel.testBuildType=x08eTest -Pdormpanel.testSuffix=.airplaytest
```

使用隔离包 `com.dormpanel.app.airplaytest` 安装并运行 `AirPlayAndroidTest` 与 `ControlCenterAndroidTest`。服务测试需要 Wi-Fi 或有线局域网。用普通发送端验证时，从系统音频输出选中接收器，播放、暂停、恢复、断开后再次连接。可用 `adb shell dumpsys audio` 检查焦点，用 `adb shell dumpsys media.audio_flinger` 检查活动输出轨道，以 `adb shell dumpsys servicediscovery` 核对 DNS-SD 注册和注销。

2026 年 11 月 28 日在 1280×800 的 X08E 实机执行了验证。JVM 单元测试 5 项、X08E 仪器测试 8 项通过。实机回应局域网 mDNS 查询，兼容测试端通过 RAOP 发送 ALAC、曲目信息、封面和进度，并执行 FLUSH、恢复、TEARDOWN 与重连。观察到 44.1 kHz AAudio 活动轨道、返回 MIUI Home 后的背景输出、暂停和断开后的焦点释放，以及 Wi-Fi 关闭和恢复时的注销与重新注册。DACP 通过 X08E 上的测试端验证了发现、状态确认、请求头和下一首命令。

本轮使用协议测试端，尚未使用 iPhone、iPad、Mac 核对系统输出选择或各机型的控制能力，也未执行真实冷启动和长时间连续播放测试。


## PR #103 审查修复

- Android 9 允许延迟授予焦点。有明确授予回调时才恢复输出。系统直接拒绝时，仅由当前会话后续的音频数据触发重试，按 1、2、4、8、16、32 秒退避，后续间隔至少 32 秒。会话结束、停止播放或关闭接收时注销焦点请求。永久失去焦点后，短暂断流不会触发抢回焦点，发送端 FLUSH 后开始的新播放段或新连接可以重新申请。
- 原生接收器按 RTSP 消息顺序分发标题、封面和进度。每个会话只保留一批待处理更新。切歌清除上一首的封面和进度，会话结束时丢弃待处理数据。
- 接收器的启用设置与服务运行状态独立。系统拒绝前台服务启动时保留启用意图，并允许下次进入应用时再发起一次启动。
- 核对锁定的 UxPlay 及 Android DNS-SD shim 后，清除了照片缓存位 13，并从 RAOP 的 cn 中移除原生 SETUP 不接受的 PCM。RAOP ft 和 AirPlay features 共用掩码 0x5A7FDE00,0x0。延续音频、RAOP 及现有配对特征，保留 UxPlay 文档用于旧式配对的位 27 和 FairPlay 交换使用的位 12、14。高 32 位为零，视频和镜像仍由既有配置关闭。 [UxPlay 配对说明](https://github.com/FDH2/UxPlay/wiki/crypto) · [开源接收器的 feature 位定义](https://github.com/openairplay/openairplay/blob/master/openairplay/receiver_device.py)

审查后的定向验证通过 10 项 JVM 测试和 5 项 X08E 仪器测试。实机配合协议测试端回读了两条 TXT 记录及 RTSP /info，播放 ALAC，并验证连续切歌、盖过上一曲的蓝色封面、800 ms 进度、暂失焦点后恢复，以及在发送端仍发包时关闭接收器。可用测试端接入时，用 `-e airplayFixture true` 运行 `AirPlayAndroidTest#externalAlacFixtureResumesAfterFocusAndClosesWhileWaiting`，发送曲目 A 后立即发送 B，B 的标题为 `Review track B`，附蓝色 JPEG 和 800 ms 进度，并持续发送 ALAC。拒绝首次申请、永久丢失和迟到的回调由定向 JVM 测试注入验证。前台服务启动被拒由仪器测试注入，实机复跑重复和快速启停以及 DACP 逐项探测、失败和新会话恢复。

上述审查验收对应首次修订，当时 DACP 控制只显示经 OPTIONS 确认的操作。本轮沿用初版对控制中心布局、卡片增删和尺寸、MIUI Home 后台输出及 Wi-Fi 恢复的验收记录。真实 Apple 设备的发现与各应用的 DACP 能力、AAC、冷启动及长时间播放仍待实测。

## 复查修复

服务启动、发现和单会话音频输出分别记录失败原因。发现失败后再次保存设置可重试监听。音频输出失败时保留重连提示，重复保存设置或同名启动请求不会中断接收器或显示虚假的启动状态。

DACP 的 OPTIONS 是可选提示。405、501 或缺少 Allow 都只表示尚未确认。明确的命令拒绝只影响该命令，暂时的网络错误保留原能力状态。认证拒绝清除本会话的操作，收到新会话后重新探测，旧会话的请求与响应不应用到新会话。


本次复查通过 10 项 JVM 测试和 7 项 Android 9 X08E 仪器测试，使用已有原生构建产物打包两种测试 APK。JVM 测试在同一播放段注入 8 次硬拒绝，第 9 次获准。X08E 结合协议发送端验证了注入音频启动失败后保存设置和重复启动仍显示重连提示，以及真实 ALAC 输出的暂失焦点、恢复、停止和连续切歌。仪器测试还验证 DACP 缺少 OPTIONS 支持时的用户命令、单命令失败、认证失败、重连与旧会话迟到响应。

本次实机复查观察到返回 MIUI Home 后仍有活动的 44.1 kHz 输出轨道，并验证了两条 Bonjour 记录、FLUSH、TEARDOWN 和 Wi-Fi 恢复后的重新发现与连接。真实 Apple 发送端互通和 AAC 播放仍未验证。
