# P0-A 运行时可行性

## 决策

采用 A 继续验证。已在 NX721J 上从手机系统安装目录启动原始 Linux ARM64 musl Codex 0.179.0，以及两个 Linux ARM64 Go 可执行文件。普通应用 UID 的进程链、初始化和真实 MCP 调用已有证据。此结论仅覆盖这个版本与 Android 14、4 KiB 页的这一部手机。模型、账号和性能另见测试表。

|方案|证据及条件|结论|
|---|---|---|
|A 直接内置|官方 npm 平台包，固定二进制，Go 静态交叉编译。三者随 APK 签名和安装，不从可写目录执行|已通过本机编译、CI 构建、指定手机进程验证|
|B Rust Android target|若 A 在目标设备出现装载、网络或沙箱硬阻塞，评估 aarch64-linux-android、NDK 链接、Bionic、TLS、系统调用和子进程适配。先保留 Core、App Server、MCP、登录、流式和 Realtime，单独记录上游补丁和每次升级的测试成本|理论可行，未维护 Fork|
|C 轻量 Linux 用户空间|只评估必要文件和兼容库，不启动 Zygote、System Server、SurfaceFlinger 或音视频 HAL。PRoot 不能被视为获得可执行权限的保证。需实测翻译开销、内存、耗电与长跑|待验证，未引入|
|D Termux|可用于对照 shell 与网络环境，UID、目标 SDK 与打包条件可能不同|不作为产品依赖或验收替代|

## 二进制与系统约束

依据 [Android 10 可执行文件限制](https://developer.android.com/about/versions/10/behavior-changes-10#execute-permission) 和 [16 KB 页适配](https://developer.android.com/guide/practices/page-sizes)。平台安装器负责解压 `lib/arm64-v8a`。程序在每次启动时读取 `ApplicationInfo.nativeLibraryDir`，核验文件可执行且不可写。没有在私有目录 chmod 后运行下载物。Java 直接启动 Go，Go 用参数数组启动 Codex 及 MCP，控制消息不拼接 Shell。进程按当前普通应用 UID 运行，未授予 ADB Shell 身份。

固定输入为 [OpenAI 官方 npm 包](https://registry.npmjs.org/@openai%2Fcodex/0.179.0-linux-arm64)。归档 SHA-256 为 `8a712f8d26f108851f47c6c0ae84d6992b2e885bf5ef7754327824226307c233`，Codex SHA-256 为 `ee3d5dc0b4aa3dd3ad758d580b91dac0e88a464d24e49c4e506d965969bbf6ac`。独立构建检查 ET_EXEC、ARM64、字节一致性、无动态解释器、PT_LOAD 对齐与 APK 对齐。当前三个程序 PT_LOAD 都为 0x10000。此项不证明实际可在 16 KiB 手机上运行。未包含 code-mode、voice-host、TUI 辅助程序或通用 Shell，未测依赖它们的功能。

## 遇到的问题

- 初次 apksigner 检查报 Missing APK Signature Scheme v2。最低 API 34 的校验实际选用 v3，构建改为明确签名并校验 v3，未关闭验证。
- 首次安装后冷启动在 PhoneWindow.getInsetsController 抛 NullPointerException。窗口视图尚未创建。将该调用移至 setContentView 之后并检查空值，实机覆盖安装冷启动成功。
- 手机没有 /etc/resolv.conf，实测 Linux Go 直接解析返回 dns_direct_unavailable。Android 系统解析成功。应用启动期间创建仅绑定 127.0.0.1 的临时 CONNECT 通道，用每次启动随机口令、固定域名和 443 端口限制请求。Java 使用手机当前网络解析，逐个尝试地址。TLS 仍由客户端与目标站点协商，根证书来自 Android 系统 CA。没有写系统配置，没有中间人证书。该机制用于 HTTPS，不能推断 UDP、WebRTC 或 WebSocket 可用。
- 首次实机系统 HTTPS 获得 HTTP 403，运行时对授权站点握手成功，chatgpt.com 达到超时。用户调整 Clash Meta 允许名单后，系统网络识别为 VPN，授权站点 HTTP 200，Go 通过本地通道访问两个站点均通过 TLS 检查。此结果不证明真实对话调用成功，也不能单独归因于 VPN。
- P0-A 采用 [官方 App Server](https://developers.openai.com/codex/app-server/) 的设备授权，配置只允许 ChatGPT，拒绝 API Key 账号。登录与沙箱配置须以固定版本实测为准。工作目录只读沙箱，审批默认拒绝，禁用通用命令、网络搜索、插件等，只开放 native_status。不能把策略配置成功当作真实 Android Linux 沙箱强隔离证据。若沙箱不兼容，维持拒绝，下一步拆分独立受限 UID 和宿主代理。

## 本地复现

从仓库根执行 `bash native/build.sh`。需要 Bash、Python 3、JDK 21、Go 1.25.5 或兼容版本、Android SDK 36 和 Build Tools 36.0.0。可用 `--codex-archive <可信缓存路径>` 离线复用，仍强制核验两次摘要。产物在 native/dist。CI 对应 .github/workflows/agentos-native-build.yml，完全独立于 Guest ROM。开发机复用本地私钥，CI 使用一次性测试私钥。测试证书不同不能覆盖安装。
