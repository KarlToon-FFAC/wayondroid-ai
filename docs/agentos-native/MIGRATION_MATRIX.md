# AgentOS Native 迁移审计

审计基线为 `agentos/p0-baseline` 的 `4efb6353ceab1945574f35ed3585c4f04fef4863`。本表中的 **代码确认** 指对该提交的实现进行核对。**理论可行** 指已找到平台 API 或迁移路径。**待实机** 指需要安装 Native APK 后取证。**当前受限** 指本阶段明确缺少后端或受权限约束。CI 与实机结果应按对应产物和测试项单独填写。Guest 的测试结果不计入 Native 验收。

## Daemon 与 Codex

以下源码路径相对于 `scripts/agentos/`。

| 基线实现 | 现有依赖与代码确认 | 复用方式与 Native 替代 | 验证和风险 |
| --- | --- | --- | --- |
| `daemon/main.go`、`voice_wakeup.go`、`voice_receipt.go` | `guestRoot=/data/local/tmp/agentos`，`consoleDir=/data/data/ai.agentos.console/files`。校验 Guest，获取 `.daemon.lock`，读写请求、状态、模型、会话和语音邮箱。通过信号与文件事件推进工作，仍有文件轮询。 | 修改路径、权限模型和 IPC。Native 的 Android Activity 托管普通 UID 的 Go Daemon，通过私有管道发送固定操作。保留有界队列、状态和取消语义。 | P0-A 仅引入最小运行时。目录所有权、临时文件和锁、重复启动、异常退出与回收待实机。 |
| `daemon/codex.go`、`steering_rpc.go` | 固定 Guest 位置和 `/.guest` 标记，检查 `getprop ro.product.name`。通过 `/system/bin/sh` 调用 `run-codex.sh`。用进程组管理子进程，文字 App Server 启动显式禁用 shell tool。设备登录走 `login --device-auth`，状态走 `login status`，使用文件凭据。 | 修改路径与启动器。普通 UID 从 `nativeLibraryDir` 以固定参数直接启动已随包签名的 ELF，工作目录和登录文件位于自己的私有目录。复用官方设备授权和 stdio JSON-RPC。 | ELF 被打包、安装后能执行、初始化、授权与真实调用分别取证。Linux 沙箱不兼容时阻断相关操作。 |
| `daemon/steering.go`、`events.go`、`context_usage.go` | 初始化后用 `thread/start` 或 `thread/resume`，支持 `turn/start`、`turn/steer`、`turn/interrupt`，消费流式和 tokenUsage 等事件。启动会话传入 `cwd=guestRoot`、`read-only`、`approvalPolicy=never`。 | 直接复用协议方法、事件类型和线程标识约束。修改路径和消息分发。模型侧无需 UI 文件邮箱。保留只读策略与固定 MCP 能力。 | 聊天、追加、取消确认、tokenUsage 与历史恢复各需验证。`approvalPolicy=never` 是 Codex 审批设置，设备执行的独立授权仍由后端负责。 |
| `daemon/model_rpc.go`、`models.go`、`quota.go` | 独立 App Server 执行分页 `model/list` 和 `account/rateLimits/read`。模型选择、推理强度及快速服务层由账号目录和本地配置驱动，当前 Guest 配置上下文为 300000。 | 直接复用目录和枚举验证思路。修改启动、缓存和 UI IPC。P0-A 优先以原始目录响应验证固定版本。 | 支持模型、服务层与额度依据实际账号返回。CI 可验证请求和解析，待登录后实机确认。 |
| `daemon/chat.go`、`sessions.go`、`session_import.go` | 公共对话记录、归档和索引使用私有文件。读取 `codex-home/sessions` 回放时核对 rollout 元数据的 `cwd`、线程 ID 和文件边界。 | 修改路径和 IPC 后复用原子写入、有界记录、线程 ID 检查。P0-A 验证 Native 自己创建的 thread 恢复。默认重新登录，Guest 的账号文件与会话留在原实例。 | 需要验证进程重启后的存储完整性、文件所有权和同账号恢复。Guest 回放结构属于固定版本依赖。 |
| `daemon/instructions.go`、`environment.md`、`deploy.py` | 将 Guest 环境提示同步到 CODEX_HOME 的 `AGENTS.md`，部署维护已存在的用户配置，工具说明含 Guest 固定路径和操作约定。 | 新建 Native 提示与配置。直接复用可公开的模型交互规则，工具范围由后端能力与确定性守卫决定。 | 代码确认。提示词只表达约定，不授予权限。 |
| `daemon/realtime.go`、`rt_session.go`、`rtpeer.go`、`rt_*` | Codex `thread/realtime/*`，App Server 与授权线程关联。Pion WebRTC 用 PCMU 传收音频，含 ICE、字幕、活动任务、会话交接、播放参考及打断逻辑。Console 通过 `rt.*` 文件与 PCM 传输通道交换数据，基于当前对话与账号所属关系约束历史。 | 修改路径与音频 IPC 后复用协议、字幕和中断逻辑。Native 用 Android 原生音频，按会话声明音频流、结束原因、字幕和控制事件。 | P0-A 当前受限。P0-B 以后验证账号 Realtime 功能、VPN/网络切换、麦克风前台服务、耳机、连续对话、打断、会话隔离及功耗。 |
| `codex/download-codex.ps1`、`codex/README.md` | 固定 OpenAI `rust-v0.179.0` Linux ARM64 musl。PowerShell 读取官方 Release asset digest，验证归档 SHA256 与 ELF 架构。README 同时提供官方 npm 平台包路径。`deploy.py` 可部署同目录 `codex-code-mode-host`，缺失时提示。 | 复用固定版本和官方来源。Native 独立管线校验下载来源、归档、二进制和 APK 项，记录版本和摘要。另查辅助程序触发条件。 | Linux aarch64 产物通过架构检查后，仍需分别验证 Android 执行、回退、沙箱和确实启动的辅助进程。 |
| `codex/run-codex.sh`、`codex/config.toml` | Guest 路径、`HOME`、`CODEX_HOME`、`TMPDIR`、`SHELL`、`PATH`，Android APEX `LD_LIBRARY_PATH`，从 `/system/etc/security/cacerts` 拼 `ca.pem`。MCP 指向 Guest 路径并逐一设置 14 个工具为批准。 | 修改路径、环境和权限模型。运行时从签名 APK 解析可执行位置，应用私有目录存储可写数据，配置声明固定的只读工具。Native 网络分别验证平台及子进程解析/信任链。 | Android 私有目录仅写数据。macOS/Linux 或 Android 平台 HTTPS 成功不能替代 Codex musl 的 DNS/HTTPS 证据。 |
| `start.sh`、`agentos.rc`、`deploy.py`、`install_console.py` | Guest Android init `sys.boot_completed` 启动 root UID daemon，启动脚本设置 APEX 库目录。部署经宿主 `run-as` 及 helper/rootless.sock 进入实例，写入 `.guest`。可为 Guest 安装 init、priv-app 或缺失的 `/etc/resolv.conf`。`daemon/main.go`、`daemon/chat.go`、MCP 邮箱代码存在将文件交给 Console UID 的所有权处理。 | 仅在 Guest 保留。Native 以 Activity 管理生命周期和应用 UID，无 Android 系统分区安装、UID 切换、`chown`、Guest 标记或自定义 `resolv.conf`。 | 代码确认。保留两套独立运行身份，Guest 产品检查继续生效。 |

## 14 项 MCP 工具

Guest `mcp/main.go` 使用 JSON-RPC stdio、协商 `initialize` 后允许 `tools/list` 和 `tools/call`，有界读取、参数 schema、每个请求的取消和错误。`mcp/guest.go` 要求真实目录、普通 `.guest` 文件和 `lineage_waydroid_arm64_only` 产品标记。MCP 使用 Guest 专用文件邮箱、动作锁和一组固定系统工具。Native 独立 MCP 保留协议边界，P0-A 的模型可见目录只有无副作用的 `native_status`。下面 14 项在 Native P0-A 的能力声明为 `Unsupported`，遇到这些请求应返回明确错误。后续按原名称和参数语义迁移，底层按能力协商。

| 工具 | 基线来源和语义 | Native 后端与复用 | Shizuku 增强与验证 |
| --- | --- | --- | --- |
| `screenshot` | `capture.go`、`preview.go`、`readability.go`、`capture_timing.go`、`screen.go`。从 `screencap` raw/PNG 获取像素，默认压缩预览，`original:true` 单次原图，输出 PNG，统一几何、旋转和耗时统计。 | P0-B。优先对已授权窗口使用 API 34 `takeScreenshotOfWindow` 或用户选择的单应用 MediaProjection。API 30 `takeScreenshot` 是显示屏级接口，观察范围或归属无法可靠约束时关闭这条路径。复用预览、无损编码、尺寸/坐标换算和计时。 | P0-A 当前受限。保留安全窗口拒绝。待实机确认缩放、旋转、窗口切换、延迟与标注和隐私内容排除。 |
| `ui_dump` | `guest.go`、`accessibility.go`、`map_ui.go`、`GuestAccessibilityService`。优先 Console 的 `a11y.*`，不可用时走 `uiautomator dump`，再向 `dumpsys activity top` 请求退化层次。 | P0-B。授权目标窗口的 AccessibilityNodeInfo，只返回有界文本、resource ID、类型、交互标志与坐标。保留密码过滤、内容上限和公共坐标映射，定义无法读取时的空状态。 | P0-A 当前受限。应用窗口和表单归属须实机确认，来源不明或敏感内容拒绝。复杂图形应用可能无可读树。 |
| `tap` | `guest.go`、`system_input.go`，`cmd input -d 0 tap`，来自最近观测的 `x/y`，`system_dock.go` 在相交时尝试让位。 | P0-C。单 stroke `dispatchGesture`，绑定窗口、坐标版本和操作会话，处理完成/取消。 | P0-A 当前受限。待实机验证悬浮控件、目标切换和并发触摸。 |
| `swipe` | 同一系统通道 `swipe`，`x1/y1/x2/y2`，默认 300 ms。 | P0-C。限定范围和时长的 stroke，复用参数界限和坐标映射。 | P0-A 当前受限。验证滚动边界、旋转和急停。 |
| `long_press` | 同一通道用相同首末点 swipe，默认 900 ms。 | P0-C。定点保持，替换执行器并复用时长校验。 | P0-A 当前受限。待实机验证阈值、菜单和取消时的窗口状态。 |
| `double_tap` | 两次同窗口 `tap`，中间等待 55 ms，第二次前再校验。 | P0-C。保留同一窗口语义及两次之间的取消和目标检查，按真实触发效果验证时序。 | P0-A 当前受限。待实机验证双击与重复单击的区分。 |
| `drag` | `cmd input -d 0 draganddrop`，总时长含长按，默认 1500 ms。 | P0-C。设计连续 stroke，保留按住、移动和释放语义。 | P0-A 当前受限。待实机验证拖放阈值、动作中途切屏和用户接管。 |
| `two_finger` | `multitouch.go`、`systemtouch/SystemTouch.java` 与 `Gesture.java`。以私有临时文件写入嵌入 DEX，`app_process` 运行 helper，通过隐藏 `InputManager.injectInputEvent` 发送多指 MotionEvent，考虑取消时释放触点。默认 450 ms。 | P0-C。两个同时开始的有界 stroke，复用坐标与时长语义。 | P0-D 可评估结构化多指动作。P0-A 当前受限。同步精度、OEM 差异和手势冲突待实机。 |
| `key` | `system_input.go` 的 `keyevent` 与 Android 13 keycode 范围。 | P0-C。仅映射经政策批准的平台操作，例如返回。Enter 等按键可能产生提交副作用，按作用单独授权，无法等价映射则 Unsupported。 | P0-D 可评估有限结构化 KeyEvent。P0-A 当前受限，待实机核对操作作用域。 |
| `input_text` | `system_editor.go`、`SystemEditorService.java`、`SystemEditorText.java`。用 `dumpsys` 检查当前窗口，使用 `settings` 查键盘并经 `ime` 临时切换。私有邮箱传 Unicode/多行，编辑器一次整字段替换并核对，记录恢复状态，完成或取消时恢复原键盘，不按 Send。 | P0-C。先验证授权窗口及可编辑节点，用 `ACTION_SET_TEXT` 并回读确认。用户可自行启用原生 IME 或接管粘贴/录入。保留整字段语义和自身表单交易校验。 | P0-D 仅评估用户批准的受限 IME 管理。P0-A 当前受限。密码、验证码及支付凭据始终由用户处理。 |
| `request_approval` | `approval.go`、`ApprovalPrompt.java`，写 `approval.request/response` 后等待单次决策，超时取消。Guest 的 `SettingsActivity` 可启用自动审批。 | P0-B。复用提示布局与等待语义。授权必须另由本地策略检查，决策绑定特定操作与授权会话，用后失效。Native 从人工确认状态开始。 | 无增强。P0-A 当前受限。明确分辨拒绝、过期、取消、已处理与旧响应。 |
| `run_ui_script` | `script.go`、`map_actions.go`，有限步骤、重复及等待，持动作锁，系统输入前校验审批状态和同一窗口，可取消。 | P0-C。复用有界解析与有限动作。每步执行和等待返回前重验权限、目标、页面、敏感状态和取消，调用与单次动作相同的守卫。 | 遵守同一原生策略。P0-A 当前受限。待实机验证中途退出与部分完成反馈。 |
| `annotate_screen` | `annotation.go`、`map_actions.go`、`ScreenAnnotations.java`、`InkStrokes.java`，`annotation.*` 邮箱、触摸穿透的无障碍浮层，支持多个圆圈、箭头、文字、自由路径、颜色、主动清理及到期。 | P0-B。复用画布、形状和路径解析，使用窗口与坐标版本，页面切换、超时、取消或权限撤回时清理。 | 无增强。P0-A 当前受限。验证旋转、触摸穿透、窗口变化和截图排除自身浮层。 |
| `end_voice_session` | `end_voice.go`、`VoiceEndInbox.java` 写入新请求 ID 到 `voice.end`，由当前 Console 会话处理并释放麦克风。 | P0-B。改会话 IPC，按当前会话身份确认结束，确保取消实时流和释放音频。 | 无增强。P0-A 当前受限。验证快速重新开启、旧 ID 隔离、音频资源释放。 |

平台限制来自 [Android AccessibilityService API](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService) 和 [Android 14 单应用共享](https://developer.android.com/about/versions/14/features/app-screen-sharing)。`dispatchGesture` 会取消正在进行的手势，不能据此宣称应用可靠感知全局触摸。

## Console 与宿主 APK

| 基线实现 | 现有依赖 | 复用方式与验证 |
| --- | --- | --- |
| `scripts/agentos/ui/AndroidManifest.xml`、`privapp-permissions-agentos.xml`、`res/xml/accessibility_service.xml` | `ai.agentos.console`，target 33，Guest 可作为特权应用豁免后台启动；无障碍使用窗口内容与资源 ID 标志，`canPerformGestures=false`；另注册临时 IME。 | 特权配置仅留 Guest。Native 使用独立较新 target，按阶段增加 Android 允许由用户开启的功能。P0-A 仅诊断入口与普通网络。 |
| `AgentFiles.java`、`ConsoleActivity.java`、`SettingsActivity.java` | 私有目录中读写并轮询 `request/response/account`、`models.json`、`sessions.json`、字幕、周用量和截图耗时。二次封装文件邮箱本身仍依赖 Guest root daemon。 | 修改 IPC 后复用 UI 可展示的数据与交互方式。P0-A 使用独立测试 Activity。控制/隐私设置须重新设计授权语义，Guest 自动审批开关不迁移。 |
| `GuestAccessibilityService.java`、`ScreenAnnotations.java`、`ApprovalPrompt.java`、`SystemEditorService.java` | 树序列化、密码过滤、浮层与审批、临时 IME。Console 私有邮箱和 `TYPE_ACCESSIBILITY_OVERLAY`；借助 Guest 权限读取全局窗口或切换 IME。 | 复用可移植解析和绘图，需重做权限模型、IPC 与窗口范围。对隐私判断、截图内容、输入法和用户取消逐项实机验证。 |
| `FloatingConsole.java`、`FloatingIcon.java`、`FloatingVoice.java` | Guest 悬浮窗、手势与位置、文字/语音入口，`FloatingIcon` 为 Drawable。语音识别使用 Android on-device SpeechRecognizer 能力探测，另依赖已有本地语音链路。 | 图形与触控状态可直接复用。平台浮层、前台入口、麦克风和会话需修改权限模型与 IPC。覆盖 P0-B 后续阶段。 |
| `RealtimeAudio.java`、`VoiceSessionService.java`、`WakeWordService.java`、`WakeBootReceiver.java` | Android 音频录放、字幕与回声/打断处理、`rt.*` 和唤醒标记。通过 Guest 可实现 Vosk/你好多多、本地语音及 TTS，开机恢复依赖特权授权或系统通知。 | 保留 PCM、Vosk、TTS 和媒体处理逻辑。替换音频邮箱及宿主音频转发，依据普通应用的前台与后台限制。后台唤醒默认关闭，需实机验证功耗。 |
| `app/build.gradle.kts`、`app/src/main/AndroidManifest.xml`、`BundledDaemon.java`、`VineVMManager.kt` | 宿主 base ID 为 `com.hexadecinull.vineos`，Debug/Voice 后缀与签名不同，当前 compile/target SDK 为 37。`useLegacyPackaging=true` 解压 `lib/arm64-v8a/lib*.so`，已有 `nativeLibraryDir` 启动宿主 helper 的案例。Guest Daemon/MCP 在宿主 APK 的 `assets/`，`BundledDaemon` 在实例启动前把已签名资产升级到已安装的 rootfs，校验 ARM64、原子替换，保留 `.previous`。 | 复用 Android 安装时布置原生程序的构建思路。仅在 Guest 保留 assets → rootfs 的覆盖机制。Native 运行时和应用由同一签名 APK 升级，不能把 Guest rootfs 更新结果当作 Native W^X 证据。 |
| `app/signing/README.md`、`AppUpdateManager.kt`、`AgentOsDelta*` | 仓库提交固定 Host Debug 测试密钥。当前 CI 则要求 Legacy Guest Console 独立签名，README 关于 Console 测试密钥的表述与当前 CI 有差异。宿主更新按包/版本和证书核对，Guest Console 有增量包、源目标校验及签名验证。 | 复用摘要、证书与版本核对思路。Native 使用独立测试/正式签名，正式私钥不入 Git。统一 Native 产品更新待 P1。 |
| `MainActivity.kt`、`input/VolumeKeyShortcut.kt`、`VolumeChordDetector.kt`、`voice/`、`GuestVolumeSync.kt` | Wayondroid 实例/快捷方式及 `VoiceEntry` 是现有入口。`MainActivity.dispatchKeyEvent` 处理双音量键，单键按状态补回音量。宿主麦克风服务、语音桥接、蓝牙通话选路、Guest PulseAudio 和音量同步用于送入实例。 | 按键状态机能复用于本 App 收到的事件。全局唤醒须走普通 Android 提供的入口，P0-A 以测试界面手动启动。Native 将直接获取麦克风和音频输出，无 Guest PulseAudio、音量同步或音频 HAL。 |
| `shizuku/ShizukuManager.kt`、`VineShizukuService.kt` | 现有 UserService 查询宿主命名空间能力，跟踪 Binder 和授权状态，接受该项目自身的探针范围。 | Native P0-A 无 Shizuku。P0-D 新建只接受 Shell UID 2000 环境的受限 UserService，校验调用方与操作，授权撤销或服务死亡时取消回退。Guest 探针不承接 Native 设备操作。 |

## CI 与证据范围

- `.github/workflows/agentos-p0-build.yml` 在 `agentos/p0-baseline` 的匹配路径及手动触发运行。Ubuntu 24.04、JDK 17、Go 依赖与 Android SDK 步骤可以借鉴。现有 Daemon/MCP 用 `CGO_ENABLED=0 GOOS=linux GOARCH=arm64` 交叉编译，分别执行 Go 测试。MCP 另外构建 `systemtouch` DEX，测试 Java 编辑器协议。Daemon 内使用 Pion WebRTC 及其传输依赖，MCP 的 Go 模块无需第三方依赖。
- Guest 工作流构建宿主 Voice、Debug 和 Guest `AgentOS.apk`，检查 ARM64 GfxStream 库、assets 原生程序、包名和 APK 证书，产出摘要、构建元数据、APK 及增量包，再发布 P0 prerelease。该流程不获取 Codex。`agentos-p0-rom.yml` 独立构建 Android 13 VROM，依赖固定系统镜像及摘要。两套 Guest 工作流继续独立保留。
- Native CI 使用独立构建入口校验固定依赖、执行 Go 协议测试、签名并检查 APK 内容，上传测试 Artifact 和对应 SHA256。安装器执行权限、进程 UID、DNS/HTTPS、App Server 交换、Codex 发现 MCP、账号授权、模型对话、取消与恢复，均按实际证据分别标注。

Shizuku 仅作为可选后端。上游 UserService 在 ADB Shell 模式使用 UID 2000，设备与 OEM 的权限范围需确认。使用有限结构化接口，禁止通用 shell、任意 Binder 或将 Harness 提升到 Shell UID，服务重启或死亡后清空已授权工作并重新协商能力。[Shizuku 官方设置指南](https://shizuku.rikka.app/guide/setup/) · [Shizuku API UserService](https://github.com/RikkaApps/Shizuku-API#userservice)
