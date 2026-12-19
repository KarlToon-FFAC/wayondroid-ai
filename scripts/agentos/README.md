# Wayondroid 内嵌系统的 AgentOS 控制台

## 在手机上使用

进入 Wayondroid，打开应用列表中的 **AgentOS**。点击登录 Codex，按页面指引使用 ChatGPT 完成设备授权。授权码只在自己的设备上使用。回到应用，刷新登录状态。可先提交“仅使用 agentos 的 ui_dump 查看当前窗口，告诉我有哪些按钮”。执行过程中可点停止。模型推理需要网络。电脑和 ADB 只参与以下开发步骤。

## 组件

- 控制台 APK 位于内嵌系统，包名为 ai.agentos.console。它用自己的 files 目录和 agentosd 交换文本请求与响应，不开放网络端口。
- 内嵌 Android 的 init 读取 /system/etc/init/agentos.rc，在开机完成时启动 agentosd。程序、配置和独立的 Codex 登录目录在 /data/local/tmp/agentos。替换 ROM 或重新解包 rootfs 后须检查启动项、DNS 和实例数据。
- Codex 通过 stdio 启动 `agentos-mcp`。输入动作由内嵌 Android 分发，读屏和浮层可使用无障碍服务。`uiautomator` 不可用时返回 `dumpsys` 的 View Hierarchy，信息可能不完整。发布构建在编译 MCP 前执行 `bash scripts/agentos/mcp/systemtouch/build.sh "$ANDROID_HOME/platforms/android-33/android.jar" "$ANDROID_HOME/build-tools/33.0.2/lib/d8.jar"`，把双指手势程序编入 ARM64 二进制。
- 这是单用户调试原型。任务可能把屏幕内容提供给模型，使用测试帐号和非敏感界面。控制台停止按钮终止当前任务，无法撤销已完成的点击。模型可请求单次操作审批，不能保证每项敏感操作都触发提示。宿主和内嵌系统共享内核。

## 开发部署

针对现有 Android 13 ARM64 Wayondroid 调试实例，先在手机启动该实例。Python 3.11+、ADB、Go 1.24+、JDK 和 Android SDK。二进制放在仓库外。按 [Codex 安装说明](codex/README.md) 获取 ARM64 musl 版本。保留 APK 签名密钥，更新需同一签名。

需要离线中文识别时，先按 [控制台构建说明](ui/README.md) 准备语音资源。以下 PowerShell 命令从 scripts/agentos 执行。先用 adb devices -l 确认 transport_id，将 $t、$codex 和 $out 设置为设备编号、Codex 二进制路径和输出目录。

~~~powershell
$env:GOOS="linux"
$env:GOARCH="arm64"
$env:CGO_ENABLED="0"
go -C mcp build -trimpath -o "$out/agentos-mcp" .
go -C daemon build -trimpath -o "$out/agentosd" .
./ui/build.ps1 -OutputDirectory $out
python deploy.py -t $t --codex $codex --mcp "$out/agentos-mcp"
python install_console.py -t $t --daemon "$out/agentosd" --apk "$out/AgentOS.apk"
python probe.py -t $t
python check_codex.py -t $t
~~~

若 /etc/resolv.conf 缺失，安装时附加 --dns 参数指定内嵌系统当前网络的 DNS 地址。不会覆盖已有文件。首次安装通过临时后台进程运行，下次启动由 init 接管。检查 getprop init.svc.agentos_console 应返回 running。probe.py 会读取当前屏幕并删除临时数据，只输出尺寸与字符数。check_codex.py 通过手机上的 Codex app-server 验证工具发现，无需登录，不会提交模型任务。

### 从 P0 预发行版更新语音组件

已有实例可下载同一版的 `AgentOS.apk`、`agentosd-linux-arm64` 和 `SHA256SUMS.txt`，核对两个文件的 SHA-256。新版 CI 宿主内置同版的 ARM64 语音服务和 Computer Use 工具。应用内更新宿主和控制台后，完整停止再启动一次 Waydroid 实例，宿主会在启动前替换已有的 agentosd 和 agentos-mcp，并分别保留 .previous 备份。仅从休眠恢复不会触发替换。手动部署时，结束语音会话和运行中的任务，保持唯一的目标实例运行，在仓库根目录执行以下命令。将下载目录填入 `$out`，将 ADB 的 transport_id 填入 `$t`。

~~~powershell
python scripts/agentos/install_console.py -t $t --daemon "$out/agentosd-linux-arm64" --apk "$out/AgentOS.apk" --no-launch
~~~

### 内嵌系统特权安装

普通安装支持在界面中手动开麦。需要在重启内嵌系统后恢复已开启的本地唤醒时，使用同签名、同版或更高版本的 `AgentOS.apk` 进行特权安装。脚本先用包管理器更新控制台，然后把 APK 和权限清单分别暂存到内嵌系统的 `/system/priv-app/AgentOS/AgentOS.apk` 和 `/system/etc/permissions/privapp-permissions-agentos.xml`。

~~~powershell
python install_console.py -t $t --apk "$out/AgentOS.apk" --system-app --no-launch
~~~

保留当前实例及应用数据。暂存成功后停止并重新启动该内嵌实例。在内嵌系统检查 `dumpsys package ai.agentos.console`，核对特权应用状态和 `START_ACTIVITIES_FROM_BACKGROUND`、`START_FOREGROUND_SERVICES_FROM_BACKGROUND` 两项授权。之后授予麦克风与通知权限，在 AgentOS 设置里显式开启后台唤醒。这个流程面向可写入系统目录的 Android 13 调试实例。系统目录不可写时仍可使用普通安装，并在重启后通过通知恢复唤醒。

升级时覆盖部署 `agentos-mcp`、`agentosd` 和控制台 APK，并更新内嵌 `CODEX_HOME/AGENTS.md` 中的 AgentOS 指引与工具配置。运行 `check_codex.py` 可确认 Codex 已发现新增工具。

## 在内嵌系统调用工具

| 工具 | 用法 |
| --- | --- |
| `ui_dump`、`screenshot` | 按任务选择。读取控件状态和边界时用节点，查看视频、图片或画布可直接截图。 |
| `tap`、`double_tap`、`long_press`、`swipe`、`drag`、`key` | 在内嵌系统默认屏上派发触摸和 Android 按键。应用是否响应需要用截图或控件状态复核。 |
| `two_finger` | 同时移动两条触摸轨迹，用于缩放、旋转及双指滑动。第一个触点从第 1 点移动到第 2 点，第二个从第 3 点移到第 4 点。 |
| `input_text` | 先点击聚焦普通编辑框。临时系统输入法核对应用和编辑器，通过输入连接一次写入并验证整个文本，随后恢复原输入法。未确认时先查看画面，避免重复操作。 |
| `run_ui_script` | 在已确认的前台应用内执行 `tap`、`swipe` 和 `wait` 步骤。可设置重复次数和轮次间隔。每次最多 300 步、120 秒，可停止。应用或审批状态变化时结束并重新核对。 |
| `annotate_screen` | 按屏幕像素绘制圆圈、文字、箭头和自由路径。标注层允许手势穿透，默认显示 12 秒，发送空 `items` 可清除。 |
| `request_approval` | 显示单次操作的说明，等待用户明确选择。拒绝、取消或超时后停止操作。 |
| `end_voice_session` | 用户明确要结束通话时调用，作为通话最后一步。静音、打断播报和结束单个任务由各自的控件和流程处理。 |

系统输入仅作用于已验证的内嵌系统，使用其现有权限。内嵌控制台没有接收 AI 操作的无障碍写入接口。已开启的浮层可暂时让出触摸区域并显示轨迹。无需改动实体机键盘。应用可拒绝事件，未提供标准输入连接的控件无法整段输入。敏感输入和系统授权应由用户处理。异常退出时下次启动工具会尝试恢复原键盘，用户已手动切换其他输入法时不覆盖其选择。

## 已有实例的选配功能

- 开启内嵌系统中的“AgentOS 无障碍控制”后可使用右侧悬浮球。轻触输入任务，拖动可改变位置。普通的界面工具在此实例下直接执行。遇到需要确认的操作，由 Agent 调用 request_approval 并等待手机上选择，超时拒绝。模型决定何时请求确认，无法保证所有敏感点击都会被识别。此提示不代替 Android 自身的权限提示。
- 登录状态来自 Codex。对话消息与工具进度在应用私有目录内显示，启动新对话不会删除此前 Codex 的本地存档。登录数据和对话数据都不应上传到 Git。
- 默认使用官方 npm 的 ARM64 Linux musl 包，保留 codex-code-mode-host 与 codex 同目录。升级已有实例时注意启动器保留现有配置，需合并 codex/config.toml 中的工具权限。
- install_pinyin.py 只接受固定摘要的 Fcitx5 Android 0.1.3 ARM64 安装包。首次显示 English 时点键盘的地球切换至拼音。
- 本地中文语音输入使用随包的 Vosk 模型，备用识别服务也须支持离线识别。宿主和内嵌应用都需要麦克风权限。宿主开关位于 Settings → Apps → Guest microphone。识别后的任务文本会发送给 Codex。
- 在宿主上检查 Wayondroid 应用 UID 的 VPN 路由，使用 ip route get <目标地址> uid <宿主应用UID>。不要硬编码 VPN 的接口编号或地址。用户可在其 VPN 应用调整分流。

## Android 13 Google 服务适配记录

本次 MindTheGapps ARM64 包 SHA-256 为 3ff2edaa75406eb4214402fca6906d4b413ab50afdb1af033d9e396992338d0b，签名者指纹与同版证书匹配。工具只对现有 Android 13 ARM64 实例追加指定系统文件。gapps_overlay.py 要保留 ZIP 时间，时间戳为零会导致 GmsCore 无法初始化模块。install_google.py 在实例私有目录下保留 before-google-*/instance.tar，包括应用数据、product、system_ext，排除空的 ssh/empty、两个运行时套接字及临时传输包。备份可能包含账号数据，请仅保存在设备应用私有目录。系统组件安装、Google 账号登录、Play Protect 认证与应用完整性检查是不同的验收项。

Android 13 包自带的 GmsCore 22.21.16 在本次真机上进入 Google 登录界面时抛出 WebView.disableWebView 异常。首次启动后使用 update_gms.py 更新至同一 Google 签名的 23.25.18（minSdk 31），来源是 [MindTheGapps 14 ARM64 20240925](https://github.com/MindTheGapps/14.0.0-arm64/releases/tag/MindTheGapps-14.0.0-arm64-20240925_175633) 中的单独 GmsCore.apk。只更新这一应用，保留原 Android 13。验证到 Google 登录界面持续运行，账号和 Play 安装未验收。

## 选择 Codex 模型

在 AgentOS 对话页点击模型名称，选择当前账号的模型，或使用“自动”跟随 Codex 默认值。模型选择对下一次提交生效，包括悬浮球提交的任务。运行中的任务保持原模型。列表随账号和 Codex 版本变化，内嵌系统不需要连接电脑获取列表。

「思考」和速度独立配置。标准、快速、极速按账号模型目录提供，切换到不支持当前速度的模型时恢复标准。快速与极速在悬浮球内显示闪电。周额度栏以账号返回的实际 7 天限额为准，显示剩余额度和上海时区的重置时间。

开发验收可在实例空闲时执行 python check_models.py -t $t，核对控制台列表和手机上 Codex app-server 的 model/list 返回值。此检查不会创建新会话或发送模型消息。

## 桌面操作反馈

轻触悬浮球可选择语音、打字或打开 AgentOS。拖动可自由放置，靠近侧边时收起。在 AgentOS 设置中选择持续对话或按住说话作为默认模式。开启云端实时语音后，长按悬浮球可进入按住说话并开始收音，松开立即静音，继续按住可发送下一段话。首次使用按提示授予权限。在 Wayondroid 前台按住一个音量键，约 0.2 秒后按下另一个，再一起松开。内嵌系统根据当前状态开始或结束语音。若系统截获同时按下的组合键，可用这种错开的按法。

在 AgentOS 设置的「语音与播报」中可开启「ChatGPT 云端实时语音」，默认关闭。开启后，语音会话使用内嵌 Codex 的 ChatGPT 登录和 WebRTC 传送音频，并显示云端返回的双方字幕。本地模式使用 Vosk 识别，提交识别后的任务文本。「只朗读回复」和「播报操作和回复」均会开启云端语音回复。关闭播报会立即停止播放，重新开启时跳过旧音频。持续对话在播报时保持收音，用户插话后清空积压的旧播放数据。

本地模式可试听、只朗读回复或同时播报操作。朗读默认关闭。需在内嵌系统安装普通话离线音色。按实际朗读文本长度调整语速，40 字以内为原速，160 字约 1.1 倍，280 字及以上为 1.2 倍，同一条回复保持相同速度。

「后台唤醒 · 你好多多」是独立选项，默认关闭。开启云端语音、授予麦克风与通知权限，并使用包含 Vosk 的 APK 后方可开启。等待时仅在内嵌系统本地识别唤醒词，持续显示麦克风通知。说出「你好多多」才开始云端持续对话。手动收音或通话期间暂停本地唤醒，通话结束后按设置恢复。可从设置或通知关闭唤醒。通知可用时，普通安装在重启后可点通知恢复。具备上述特权权限的 Android 13 安装会按已保存的开关恢复本地监听。

LiveFeedback 在文本任务和云端语音执行操作时绘制光边、点击与滑动提示、按键反馈。云端语音等待输入期间，光边会淡出。字幕来自 Codex 的公开消息和工具事件。长消息看完整对话。屏幕截图可能包括反馈层和标注，无障碍树排除反馈层。控制台和审批界面抑制动效。

2026-12-18 真机记录：使用 GPT-6.2-Sol 在 Google Play 内通过界面安装并启动小红书。包名 com.xingin.xhs，版本 9.59.0，installerPackageName=com.android.vending。随后通过桌面动画测试确认上滑进入应用列表、无障碍读取图标和返回主屏幕。


实时语音在连接期间接收麦克风输入。连接完成后跳过开头的静音，保留开口前 300 毫秒。正常发送每包 20 毫秒，按发送时刻读取采集文件。排队达到 200 毫秒时，优先在波形相近的周期之间交叉淡化。连续找不到匹配时，临时加速 5%，可能略微改变音高。压缩长静音时保留至少 400 毫秒停顿以及下一句前的 120 毫秒。正常跟上收音后不再压缩。

排查延迟时，同时更新内嵌系统的 `agentosd` 和控制台 APK。分别用外放和蓝牙耳机测试，保持网络、录屏开关和说话内容一致，分开比较连接耗时、已连接后的连续问答和插话。蓝牙播放与实际录音输入可能使用不同设备，需要在通话期间核对宿主的活动音频路由。

控制台私有目录中的 `rt.timing` 只保存事件名和毫秒数，不保存音频、转写、设备或会话标识。

- `peer_connected`、`first_input_packet`、`first_voiced_packet` 是从收到请求开始的时间点。最后一项使用振幅阈值，可能包括环境噪声。
- `backlog_current_ms` 和 `backlog_peak_ms` 是本地采集文件的未发送时长及峰值，每秒最多刷新一次，不包含蓝牙、网络和播放延迟。
- `round_N_*` 保留最近八轮的相对时间点。比较 `speech_stopped`、`user_delta`、`user_done`、`assistant_delta` 和 `tool_started` 可以区分断句、转写和工具启动。轮次由事件顺序估计，服务端未发语音检测事件时对应字段缺失。助手有可能先于用户终稿返回。

外放时，宿主优先使用 Android 通话录音预设，内嵌系统尝试启用会话级回声消除。应用使用播放参考与收音的时延和相关性识别插话，没有平台回声消除时尝试估计并减去回声。检测到插话后立即停播并继续收音。控制台与守护进程通过 `rt.interrupt` 协商 v3 标记，记录发言开始和结束时已写入的播放字节数，保留边界之后的新回复。旧版按静音间隙兼容。按序收到的播放包立即交付，遇到序号缺口最多等待 30 毫秒纠正乱序。

云端语音结束后，已确认的转写和回答保存在内嵌系统当前聊天记录中。再次开麦时优先续接已落盘的 Codex 线程，额外只带入同一对话中最近的公开消息，最多 88 条、合计 20 KiB。不会主动建立额外云端通话。长时间运行工具时保留对话和最近的工具动态。设置页「语音与播报」显示最近一次连接的启动时间、带入消息数、云端启动通知数和媒体网络恢复次数。这些数字来自 `rt.timing`，不记录语音、转写或账号。

更新时一并更新 Voice 宿主和内嵌 AgentOS，停止并重新启动实例以加载新版守护进程。实机验收覆盖耳机和外放连续插话、立即挂断重开、切换到另一会话再切回、执行长任务后查看蓝色边光，以及关闭语音后新建对话。核对同一会话能回忆上一轮内容，新对话不会继承它。单次字幕变化不能用于判定语音已重新连接。

语音会话期间只绘制一个字幕岛。新版控制台在 `rt.start` 前将会话 ID 写入 `rt.caption`，守护进程随后在同一文件原子更新两方的最新语句和序号，旧版仍支持单条字幕。文件通知合并时先处理用户字幕，交给助手后不允许同一句终稿反抢。开启播报时，界面按首段有声 PCM 和 AudioTrack 队列估算交接时刻，音频缺失时仍显示文字。插话依据本地检测或服务端语音开始事件，转写迟到不会清空播放队列。云端连接由手动开麦、按住说话或已开启的本地唤醒触发。守护进程通过 `inotify` 接收开麦请求，文件轮询作为兼容路径。

## 实例睡眠与 GPU 实验

GitHub Actions 的 AgentOS P0 APK 在自动推送构建和手动构建时都打包 ARM64 GfxStream。Voice 和 Debug 宿主 APK 任一缺库或库为空都会阻止发布。更新时选择同包名、同签名的宿主 APK，保留实例及原有渲染选项。单独更新内嵌系统的 AgentOS.apk 不会更新宿主 GPU 库。本地 Linux 构建需先运行 `scripts/gpu/build-gpu.sh` 再打包。

已验证的 Adreno 750 路径使用 Skia Vulkan，启动后可用 `dumpsys gfxinfo com.android.launcher3` 检查 Pipeline，并用 `dumpsys SurfaceFlinger` 确认实际设备。

Android + kumquat 构建使用 Mesa 06 同步提交等待信号，GfxStream 04 在图像视图创建时拒绝失效句柄。gralloc 对 CPU 写入的 YV12/NV12 视频保留原始平面，另行上传 RGBA 纹理。遇到 Android 13 的 `BlobCache::clean` 崩溃时，按 [P0C 手册](../../docs/agentos/P0_INSTALL_TEST.md) 核对 `host/hwui_compat.py` 的适用范围与恢复方式。该工具不随宿主更新自动改写镜像。

在仓库根目录执行以下离线检查。设置 `HWUI_ORIGINAL` 为原版 `libhwui.so` 路径后会额外执行实库校验。测量宿主 GPU 图层时使用 `python -B scripts/agentos/host/gpu_frames.py -t <transport-id> --seconds 5`。

```sh
python3 -B scripts/agentos/host/test_hwui_compat.py
python3 -B scripts/agentos/host/test_networkstats_compat.py
python3 -B scripts/agentos/host/gpu_frames.py --self-test
cc -std=c11 -O2 -Wall -Wextra -Werror scripts/agentos/host/test_gralloc_yuv.c -o /tmp/test_gralloc_yuv
/tmp/test_gralloc_yuv
```

在宿主实例卡片点击暂停图标可让内嵌系统睡眠。睡眠会冻结内嵌进程并关闭宿主的后台麦克风通道，AgentOS 的任务和唤醒也会暂停。点击恢复或打开该实例的应用快捷方式，可继续原实例。恢复后核对网络、应用和语音会话状态。

实例启用 GfxStream 后，在下次启动时生效。出现兼容性问题时可关闭加速，使用软件渲染排查。当前 Vulkan 实验配置关闭 `VulkanExternalSync`，用于规避 Adreno 750 驱动的外部同步问题。图形功能与性能以具体机型、驱动和真实 GLES/Vulkan renderer 的测试为准。`host/composer_compat.py` 针对单一已知 HIDL composer 摘要，适合已停止的匹配调试实例，并保留可校验的原始库备份。GPU 的构建和验收步骤见 [P0 安装与真机测试手册](../../docs/agentos/P0_INSTALL_TEST.md)。

### 卸载回归

原实例卸载后出现 `UID_REMOVED`、`NetworkStatsService.deleteKernelTagData` 和 `IBpfMap.forEach` 空指针时，先核对 [真机记录](../../docs/agentos/P0_INSTALL_TEST.md)。工具限定为单一已停止的 Voice 实例，核对 `system/apex/com.android.tethering/javalib/service-connectivity.jar` 原始 SHA-256、五个字段以及产物 SHA-256。它在内嵌系统逐项跳过缺失的统计表，不变更宿主网络权限。

使用 Python 3.11+ 和 JDK 17+。将 [dexlib2 2.5.2](https://repo.maven.apache.org/maven2/org/smali/dexlib2/2.5.2/dexlib2-2.5.2.jar) 和 [Guava 32.0.1-jre](https://repo.maven.apache.org/maven2/com/google/guava/guava/32.0.1-jre/guava-32.0.1-jre.jar) 放在本地，设置 `NETSTATS_CLASSPATH` 为两个 JAR 路径组成的 Java 类路径。Windows 用分号分隔，Linux 用冒号分隔。给 `NETSTATS_ORIGINAL` 指定原版 JAR 路径后，离线测试还会实际重建并检查 DEX 和资源。

```sh
# 已停止实例。备份位于该实例的 rootless/service-connectivity.original.jar
python3 -B scripts/agentos/host/networkstats_compat.py -t <transport-id> <instance-uuid>
# 启动原实例后，用 SDK Build Tools 和临时签名生成无权限、无代码的独立测试包
python3 -B scripts/agentos/host/test_guest_uninstall.py -t <transport-id> <instance-uuid> --sdk "$ANDROID_HOME" --rounds 3
```

如需恢复，在实例停止后给第一条命令加 `--restore`。恢复和重复校验无需 Java 依赖。工具不会重新安装用户已卸载的应用。重新导入 ROM 后需重新判断是否适用。运行测试包时会触发正常的系统安装与卸载广播，失败时按输出中的唯一包名核对是否有残留。

## 手机定位和通话中断排查

在宿主设置中开启「共享手机定位」，允许位置权限。检查手机和内嵌 Android 的定位总开关，给地图应用授予使用期间的位置权限。进入运行中的实例后，仅在前台接收手机定位，退到后台或画中画时取消。桥接通过内嵌系统的 Android 测试位置提供程序转发真实坐标，部分地图会拒绝模拟来源。不会自动开启任一系统的定位总开关，也不向地图应用授予模拟位置权限。

连续语音的录音和播放文件分别限制为 128 和 192 MiB，按两端采样率折算各约 70 分钟，云端也可能提前结束。遇到中断请记录提示和已通话时间，不需要提供语音内容。短暂 ICE 断连可等待底层恢复，不自动建立新的计费会话。

## 截图和坐标

MCP 只调整送给模型的画面。按比例缩小到长边不超过 960、总面积不超过 60 万像素，不放大小画面。Android 13 上优先直接处理本地 RGBA 帧，在缩小后编码一次 PNG，遇到其他格式回退到系统 PNG。屏幕端保持原始显示清晰度。像素减少量不等同于计费 token 减少量。

每个 stdio 连接单独记录显示尺寸。无障碍树的 bounds 使用与截图相同的画布。点击、滑动、脚本及标注工具在执行前统一转换回内嵌屏幕坐标。尺寸变化时中止旧坐标的操作，重新观察后再执行。Android Activity 视图回退信息中的父级相对位置不会当成屏幕绝对位置。

默认截图通过面积重采样、有限边缘增强和无损 PNG 编码保留操作细节。仅当必要的小字、图标等无法辨认时，使用 `screenshot(original=true)` 获取系统 PNG。该次观察使用原图坐标，后续普通截图恢复默认尺寸，模型不做坐标换算。

在 AgentOS 主界面可查看最近两分钟内的截图耗时和 PNG 大小。取屏包含 Android 合成和读取画面，处理包含本地缩放与编码，交给 Codex 包含 MCP 序列化和写入本地管道。工具完成后仍可能等待网络、模型或下一步调度。本地计时无法直接测出上传和推理各花了多久。诊断只保留最近一次的阶段、时间和大小，不保存图片或内容。
