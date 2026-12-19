# Wayondroid 内嵌系统的 AgentOS 控制台

## 在手机上使用

进入 Wayondroid，打开应用列表中的 **AgentOS**。点击登录 Codex，按页面指引使用 ChatGPT 完成设备授权。授权码只在自己的设备上使用。回到应用，刷新登录状态。可先提交“仅使用 agentos 的 ui_dump 查看当前窗口，告诉我有哪些按钮”。执行过程中可点停止。模型推理需要网络。电脑和 ADB 只参与以下开发步骤。

## 组件

- 控制台 APK 位于内嵌系统，包名为 ai.agentos.console。它用自己的 files 目录和 agentosd 交换文本请求与响应，不开放网络端口。
- 内嵌 Android 的 init 读取 /system/etc/init/agentos.rc，在开机完成时启动 agentosd。程序、配置和独立的 Codex 登录目录在 /data/local/tmp/agentos。替换 ROM 或重新解包 rootfs 后须检查启动项、DNS 和实例数据。
- Codex 通过 stdio 启动 agentos-mcp。支持截图、点击、滑动、按键、无障碍文本写入和 UI 层级。uiautomator 不可用时返回 dumpsys 的 View Hierarchy，信息可能不完整。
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

开发验收可在实例空闲时执行 python check_models.py -t $t，核对控制台列表和手机上 Codex app-server 的 model/list 返回值。此检查不会创建新会话或发送模型消息。

## 桌面操作反馈

轻触悬浮球可选择持续语音、打字或打开 AgentOS。长按悬浮球可连续说多句话，松开停止收音。拖动可自由放置，靠近侧边时收起。

在 AgentOS 右上角菜单的「语音设置」中，可开启「ChatGPT 云端实时语音」。默认关闭。开启后，点悬浮球的麦克风会通过内嵌 Codex 的 WebRTC 会话发送音频，手机端跳过 Vosk，直接显示云端返回的双方字幕。「只朗读回复」和「播报操作和回复」均会开启云端语音回复。「关闭播报」立即停止播放，重新开启时跳过旧音频。播报期间继续收音，检测到新的用户话语时清空积压的播放数据。连接失败时不提交字幕。长按悬浮球仍使用本地识别并提交文字。结束实时会话会中断该会话正在执行的操作。

本地模式可试听、只朗读回复或同时播报操作。朗读默认关闭。需在内嵌系统安装普通话离线音色。按实际朗读文本长度调整语速，40 字以内为原速，160 字约 1.1 倍，280 字及以上为 1.2 倍，同一条回复保持相同速度。

LiveFeedback 在内嵌任务运行期间绘制不抢焦点的屏幕光边、点击与滑动提示、按键反馈。字幕来自 Codex 的公开消息和工具事件，逐字呈现，不读取内部推理。长消息看完整对话。屏幕截图可能包括字幕像素，无障碍树排除反馈层。控制台和审批界面抑制动效。

2026-12-18 真机记录：使用 GPT-6.2-Sol 在 Google Play 内通过界面安装并启动小红书。包名 com.xingin.xhs，版本 9.59.0，installerPackageName=com.android.vending。随后通过桌面动画测试确认上滑进入应用列表、无障碍读取图标和返回主屏幕。


在「思考」旁的速度按钮可选标准、快速或极速。快速和极速会在悬浮球右上角显示闪电。可选档位取自账号的模型目录，切换到不支持当前速度的模型会恢复标准。速度与思考强度独立，快速和极速可能增加额度消耗。

输入文本先聚焦可编辑控件，使用 agentos.input_text 一次替换目标文本。无障碍服务验证写入结果，拒绝密码框，失败时不会自动模拟按键。查看媒体画面可直接截图，定位控件可读取节点，无固定调用顺序。


实时语音在连接期间接收麦克风输入。连接完成后跳过开头的静音并保留 300 毫秒预留音频，缓冲积压时压缩长静音。rt.timing 记录本次启动各阶段的耗时（毫秒），不包含音频或转写文字。

外放时，宿主优先使用 Android 通话录音预设，内嵌系统尝试启用会话级回声消除。应用使用播放参考与收音的时延和相关性识别插话，没有平台回声消除时尝试估计并减去回声。检测到插话后立即丢弃队列中的旧语音，继续收音。测试代码位于 ui/tests/RealtimeEchoProcessorTest.java，实机验收需覆盖实体机扬声器回放和用户同时说话两种场景。

语音会话期间只绘制一个字幕岛。插话优先显示用户字幕，延迟到达的旧回复不会立即覆盖用户发言。点麦克风才建立云端连接，打开悬浮菜单不会提前发起会话。守护进程通过 inotify 接收开麦请求，文件轮询作为兼容路径。
