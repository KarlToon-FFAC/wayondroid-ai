# AgentOS Native 架构

基线为 `agentos/p0-baseline` 的 `4efb6353ceab1945574f35ed3585c4f04fef4863`。P0-A 通过一套独立 APK 实验验证原生运行时。本文区分代码路径、后续设计和需实机验证的行为。

## 当前内嵌系统

Wayondroid 宿主 APK 以普通应用身份运行 tawcroot 用户态运行时、用户态 Binder 及显示、输入和音频桥，管理 Android 13 内嵌实例。实例中的 Android init 启动拥有内嵌 root UID 的 `agentosd`。Console `ai.agentos.console` 通过自己的私有目录与 Daemon 交换请求、对话状态、会话、审批和音频信号。Daemon 通过 `run-codex.sh` 启动 Codex。Codex 通过 stdio 调用 `agentos-mcp`。MCP 校验实例标记、产品属性及目录，然后通过固定系统命令和 Console 服务观察及操作内嵌系统。Guest 的 Linux UID、目录和系统后台权限只适用于内嵌环境。

```mermaid
flowchart LR
    Host[Wayondroid 宿主 APK] --> Runtime[用户态运行时和设备桥]
    Runtime --> Init[内嵌 Android init]
    Init --> Daemon[内嵌 agentosd]
    Console[内嵌 Console] <-->|"私有目录邮箱和音频通道"| Daemon
    Daemon <-->|"stdio JSON-RPC"| Codex[Codex App Server]
    Codex <-->|"stdio MCP"| MCP[内嵌 agentos-mcp]
    MCP --> System[内嵌 Android 系统输入和截图]
    MCP <-->|"请求和应答邮箱"| Console
```

现有入口和构建仍保留在 `app/`、`scripts/agentos/`、`agentos-p0-build.yml` 与 `agentos-p0-rom.yml`。依赖细节见[迁移矩阵](MIGRATION_MATRIX.md)。

## Native P0-A 数据流

独立应用 `ai.agentos.nativeprobe` 以 Android 14 为最低版本，target SDK 为 36。验证界面是普通 Java Activity。Native 应用包只有运行时实验所需的权限和组件。进程均在应用普通 UID 下运行，独立应用包名及数据目录允许与 Wayondroid 同时存在，实际同装须在目标设备验证。

```mermaid
flowchart LR
    Activity[Native 测试 Activity] <-->|"私有 stdin/stdout · JSONL"| D[Go libagentosd.so]
    Activity --> Export[系统文件选择器导出诊断]
    D <-->|"stdio · App Server JSON-RPC"| C[Codex 0.179.0 libcodex.so]
    D <-->|"不联网的 MCP 自检"| M[Go libagentosmcp.so]
    C <-->|"stdio · MCP"| M
    C <-->|"本机认证 CONNECT · 透传 TLS"| Tunnel[Activity 的受限网络桥]
    Tunnel <-->|"Android 网络 · 官方服务域名"| Cloud[官方服务]
    C --> Files[应用私有登录与会话目录]
```

| 层 | P0-A 职责 | 后续边界 |
| --- | --- | --- |
| 交互 | `native/app/` 的 Activity 启动和停止运行时、调用固定诊断与任务操作、展示必要状态及导出脱敏诊断。 | P0-B 起加入用户授权、悬浮入口、字幕、语音、标注与人工审批。 |
| Harness | `native/runtime/cmd/daemon/` 托管固定版本 Codex。向上提供启动、自检、账号和文本任务，保留 App Server 方法语义。Codex 保有账号、线程、模型选择和流式交互。 | P0-B 起验证 Realtime、用户指令追加、额度、任务展示和历史会话体验。 |
| MCP | `native/runtime/cmd/mcp/` 提供 stdio MCP，仅发现无副作用的 `native_status`。其结果报告当前能力状态。14 个 Guest 工具在本阶段标为 Unsupported。 | 保留原工具名称及参数语义，能力声明先于注册。模型只能请求结构化操作。 |
| 权限执行 | 固定操作集合、最小能力、应用普通 UID、私有目录及 Codex 只读策略。无设备观察或操作权限。 | 形成独立的本地确定性守卫，每次调用重验用户授权、目标、前台窗口、权限代次、期限与敏感状态。 |
| 后端 | 应用本地只读诊断。 | 原生 Android 是 P0-B/P0-C 的首选。按授权协商使用 Shizuku Enhanced，Wayondroid Guest 作为独立执行环境，远程 Android 后续评估。 |

## 进程与 IPC

- Activity 从 `ApplicationInfo.nativeLibraryDir` 解析三个固定程序。APK 放置 `lib/arm64-v8a/libagentosd.so`、`libcodex.so`、`libagentosmcp.so` 并请求安装时将原生文件解压到只读安装位置。这里的 `.so` 后缀用于 Android 包装规则，程序通过子进程入口执行。以真实安装后的可执行权限、加载与返回码来验证。Android 10 起的应用可写目录 W^X 限制和较新设备的 ELF/ZIP 对齐要求同时适用。[Android 10 执行权限变化](https://developer.android.com/about/versions/10/behavior-changes-10#execute-permission) · [Android 16 KB 页适配](https://developer.android.com/guide/practices/page-sizes)
- UI 与 Daemon 使用单行 JSON，通过继承管道连接。命令包括 `selftest`、`version`、`network`、`server`、`mcp`、`registry`、`account`、`login`、`models`、`chat`、`resume`、`steer`、`interrupt`、`stop`。Daemon 返回固定操作名、状态和结果码，按需返回仅用于界面显示的文本。输出有长度限制。诊断导出独立筛选字段，排除模型内容、设备码、账号细节与原始 stdout/stderr。
- Daemon 与 Codex 使用 App Server stdio JSON-RPC。`initialize`、`initialized`、`model/list`、`thread/start`、`thread/resume`、`turn/start`、`turn/steer`、`turn/interrupt` 分别承担初始化、模型、线程及轮次生命周期。任务控制兼顾流式事件。账号登录使用官方设备授权，Native 维护自己的授权文件；P0-A 不依赖 API Key。额外的 `account/*`、Realtime 与 token 用量仍以该版本协议和账号可用的功能为准。
- Codex 与 MCP 使用另一对 stdio 管道，服务器声明和命令指向 APK 固定的 `libagentosmcp.so`。独立 MCP 自检能证明 `initialize`、`tools/list` 及 `tools/call` 的直接往返。Codex 发现该服务器和模型实际调用 `native_status` 必须从 App Server 证据再次核对。运行时控制 IPC 仅走管道，无对外 Binder 接口。

## 权限和数据

- 执行路径来自安装目录。`HOME`、`CODEX_HOME`、`TMPDIR` 与任务工作目录均在本应用私有文件树，保存各自所需数据。文件锁保护单一运行实例，配置和持久化状态使用同目录原子写入。应用升级重新获取安装路径。已启动程序、工作目录与凭据目录的版本或世代变化要分别取证。
- Codex 维持 `read-only` 工作区以及禁用通用 shell、可变插件、用户工程指令加载等 P0-A 约束。仅配置并注册 `native_status`。Linux 沙箱若在 Android 上启动失败，记录结构化错误并停在失败层级。应用 UID 在 Android 上提供系统级权限边界，同 UID 进程仍能接触同一应用私有资源。数据流、日志与未来授权策略详见[安全模型](SECURITY_MODEL.md)。
- Linux musl 的 DNS 与 Android Bionic 的解析方式有差异。`Tunnel.java` 的备选网络路径使用 127.0.0.1 上的会话随机认证和固定官方域名的 HTTPS CONNECT 白名单，经 Android 网络解析目的地址，透传 TLS，由客户端完成证书校验。此桥只承担网络连接，运行时命令仍经私有管道。平台网络探针、Go Daemon 探针、Codex 账号与模型请求分别取证。VPN、IPv4/IPv6、Wi-Fi/移动网络切换和信任链仍需实机验证。凭据、聊天与登录码不可进入诊断。运行时网络限制见[运行可行性](RUNTIME_FEASIBILITY.md)。

## 生命周期

1. 用户启动测试界面。Activity 创建应用私有目录，读取本次安装的 `nativeLibraryDir`，拉起 Daemon，并分开处理标准输出及诊断。代码路径可审查，目标设备仍需证明进程 UID、ELF 加载和退出码。
2. Daemon 先校验环境与锁，按用户触发启动版本、网络、自检、MCP 探针或 Codex App Server。一次主操作占用服务管道，活跃文字轮次可接收受限的追加、打断。设备登录和文本请求由用户发起。
3. 正常停止时取消活跃操作、关闭 App Server 与 MCP、等待子进程回收，并释放锁。Activity 结束和管道 EOF 触发清理流程。异常退出、锁屏、超时、系统回收、重启和升级需要对照设备进程表和诊断码验证。P0-A 无开机常驻服务。
4. 再次打开时以本应用持久化的线程为恢复候选，向 Codex 发 `thread/resume` 并确认回复匹配。读不到有效线程时提示重新开启。账号、对话和本地诊断分别记录生命周期。

## P0-B 之后的执行边界

观察和控制是独立授权。用户选定目标应用及任务后，进入 **Observe**，只获取相应窗口的信息。**Guide** 可进行语音与标注，操作权仍由用户保持。只有用户进一步明确批准，**Control** 才允许有时限的结构化操作。**Paused** 和 **Sensitive** 冻结执行并使待执行请求失效，恢复需重新确认。**Standby** 不采集屏幕或持续上传音频。

未来 Android 后端用可授权的单应用 MediaProjection 或窗口截图，后续才引入经用户开启的 Accessibility 手势。敏感窗口、认证、支付或目标不明时交还用户。普通 Android API 无法保证感知所有触摸，应保留随时可达的急停，并评估语音打断与触摸冲突。未来 Shizuku 只在用户启用 ADB Shell 模式、权限有效且命中结构化白名单时工作。Shizuku 服务死亡或权限撤销后应取消待执行操作并重新协商授权，基础运行保持普通 UID。[Android 单应用共享](https://developer.android.com/about/versions/14/features/app-screen-sharing) · [Android AccessibilityService API](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService) · [Shizuku API](https://github.com/RikkaApps/Shizuku-API#userservice)
