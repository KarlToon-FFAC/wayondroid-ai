# AgentOS Native 阶段验收记录

## P0-A 真机补验

NX721J 恢复无线调试后，使用本地相同证书覆盖安装 `07e4e26`。这一次冷启动用时 220 ms。脱敏事件中出现 `chatgpt_authenticated`、`thread_resumed` 和 `stopped`，停机后进程表仅剩普通应用进程。此次没有发起模型轮次。下文先前关于缺少真机恢复证据的记录由本次补验更新。

## P0-B 验收范围

普通聊天和同屏指导都提供两种互斥的语音入口。参见[语音和同屏验收](P0B_ACCEPTANCE.md)。本阶段未开放手势、键盘和设备接管。

- 运行时通过 Go 单元测试、竞态检查和 vet。WSL 中使用没有账号的新目录和实际 Codex CLI 0.179.0 验证两种配置的 App Server、工具注册和 `native_status`。30 秒长度的合成音频在未登录时返回 `dictation_login_required`，通话请求返回 `login_required`。未对用户账号注入合成指令。
- 独立 MCP 进程与模拟窗口服务做了本地回环测试。普通模式仅 1 项工具，拒绝所有 5 项同屏请求。指导模式共 6 项，截图、节点、标注、确认和结束语音请求通过，模拟点击被拒。图片压力测试用 6 MiB 合成载荷，仅验证了协议传输。
- JVM 的 9 项语音断句检查包括开头立即说话、低音量、延迟开口、静音、孤立杂音和 30 秒上限。输入为合成音量序列，未测麦克风硬件或转写准确率。权限检查使用独立 XML 测试。
- 用户现场说话、登录账号云端转写、双工打断、跨应用遮挡、敏感窗口、标注对齐和功耗仍须另验。普通聊天页可独立验收语音，无需授权屏幕。不得经无线调试替用户开启麦克风或无障碍。

### P0-B 首包真机结果

- 代码提交 `1c120cfc4136ddd447ab9552d2c4345e5d5f8867`。[独立构建](https://github.com/KarlToon-FFAC/wayondroid-ai/actions/runs/50641334212) 成功并生成 [CI 测试包](https://github.com/KarlToon-FFAC/wayondroid-ai/actions/runs/50641334212/artifacts/17372166612)。没有发布 Release。CI 临时签名不能覆盖本机签名版。
- 本地 `0.2.0-p0b+1c120cfc4136`，versionCode 10215，APK SHA-256 为 `85d420c1c70cb31a6aecbd378d387865a011667c5aad4ace93a95f4adcdc8124`。证书与 P0-A 相同。已在 NX721J 覆盖安装，实测冷启动 198 ms，ChatGPT 登录状态保留。
- 首次自动恢复报 `thread_resume_rpc_timeout`，期间应用进入后台。前台手动点“恢复”，得到 `thread_resumed`，用时 324 ms。原因尚未确定。不能据此认定自动恢复完全可靠。
- 首页“单次语音”和“持续通话”分别弹出对应说明，均在应用内取消。未确认录音权限、未录音或上传语音。点“停止”后得到 `stopped`，进程表仅剩应用进程。

### 独立桌面悬浮球

- [12a6831 构建](https://github.com/KarlToon-FFAC/wayondroid-ai/actions/runs/50644359234) 已通过。17 项权限与清单测试通过，打包时再次核对服务导出和权限。手机安装使用本机证书。安装版本 10217，APK SHA-256 为 `9df23b88f3a2fff23d2d773e63b806b8a17c53adfb0e92b5f889e021606b4daf`。
- NX721J 覆盖安装后冷启动 210 ms，已确认 `chatgpt_authenticated`、`thread_resumed`（3167 ms）和 `stopped`。在首页检测到“开启悬浮球”。未代为授权应用上层显示、录音或无障碍。
- 桌面入口独立于读屏。用户手动授权后，选择仅文字或启用语音，按 Home 回桌面。用户可见的前台服务负责保持悬浮球。进入主界面或指导会话时隐藏，关闭桌面球后停止服务。需现场验证位置记忆、边缘收起、蓝色光边下的触摸、锁屏停麦、两种云端语音及长按释放。

### 桌面球真机补验

- [8eaf762 构建](https://github.com/KarlToon-FFAC/wayondroid-ai/actions/runs/50644828283) 通过。NX721J 同签名覆盖安装版本 10218，APK SHA-256 为 `9944570b601355ad0bd4edaff53d6ba47c79d7f34f7ca3e914191f836cb3bfbf`。冷启动 188 ms，登录有效，原会话恢复 145 ms，空闲进程正常退出。
- 检查到系统已允许显示悬浮窗。触摸区域有其他窗口遮挡，改用主界面内的键盘焦点操作“开启悬浮球”，核对模式弹窗后选择“仅文字”。回桌面后系统报告 DesktopService 在前台，悬浮窗权限处于使用中。未发起录音或模型请求。
- 通过本应用的窗口坐标验证 156 × 156 像素球体在右侧半收起。点击后展开，再点出现单独的菜单窗口。关闭菜单并拖离边缘后，窗口停在选定的位置。未触发系统拒绝挂载的分支，未验收动画观感、真实语音、跨应用标注与锁屏。

## P0-A 原始记录

## 范围与结论

从 `agentos/p0-baseline` 的 `4efb6353ceab1945574f35ed3585c4f04fef4863` 建立 `agentos/native-runtime`。未改原有 Guest 源码、签名或 CI。方案 A 在 NX721J 上已跑通普通 UID 的 Codex、MCP、设备登录及一轮真实对话。产品级控制、语音和能耗对照不属于该结果。

|提交|范围|
|---|---|
|0c35749|项目边界、架构、安全设计、审计矩阵和路线图|
|555f361|native/runtime 内的 Go 控制器、Codex RPC、受限 MCP 与协议测试|
|b8bbb75|独立 APK、Android 解析和 HTTPS 通道、构建工具及 CI|
|7db4652|限定 GPT-6.1 Terra 标准速度，改进登录诊断，实机完成账号与对话验证|
|28b17b9、66e310c|协作约定、安装手册和可行性文档|
|4fc8c45、0e907b9|补充模型保护测试，统一登录状态，对原安装同签名升级并重验|

## 分层证据

- **编译和签名**。本地 WSL 使用 Go 1.25.5、JDK 21、Android SDK 36、Build Tools 36.0.0。通过 Go 测试、竞态检查和 vet，APK 通过 v3、ELF 和对齐检查。CI 另签，构建中的测试不使用真实账号。
- **安装和运行**。NX721J、API 34、ARM64、4 KiB 页，SELinux Enforcing。无线 ADB 安装和验收。实际进程表显示应用 → libagentosd.so → libcodex.so → libagentosmcp.so，同一普通应用 UID。实机可同时查询到 ai.agentos.nativeprobe 和 com.hexadecinull.vineos.voice。未修改物理系统权限。未要求 Shizuku、Guest 或电脑代跑。
- **协议与网络**。设备版本 7db4652 的一次自检中，private_runtime_ok 194 ms，codex_version_ok 17 ms，系统 DNS 返回 IPv4，VPN 下系统 HTTPS 返回 200。Go 直接解析不可用，认证通道的 https_auth_tls_ok 和 https_chatgpt_tls_ok 均通过。app_server_initialized 132 ms，独立 MCP 列表及 native_status 总用时 26 ms，Codex 注册与原生工具调用总用时 3249 ms。时间均为单次样本，不代表平均延迟。
- **授权**。首轮设备码请求成功，约 80 秒后客户端报告 device_login_unsuccessful，旧版未细分原因。后续独立授权后 28002 ms 得到 chatgpt_authenticated，重新启动进程后 account/read 成功。model/list 成功。升级至 0e907b9 后冷启动 202 ms，自动读账号在 2822 ms 后确认有登录状态，实机界面显示“账户状态 · 已登录”“已登录 · ChatGPT 账户”和刷新入口。没有复制 Guest 令牌。
- **真实文本**。7db4652 仅发送一次固定短消息，catalog、thread/start 及 turn/start 锁定 gpt-6.1-terra、标准服务档。turn_started 83 ms，first_text_delta 4246 ms，token_usage 4543 ms，turn_completed 4561 ms。此处不保存用户内容或账户标识。
- **权限与隐私**。MCP 允许一个无副作用工具，其他 14 种设备能力不可用。直接调用和通过 Codex 的显式调用均已实测。未把 RPC 测试计为模型自主调用。手机未执行屏幕控制任务。登录信息、消息、账号标识不进入导出诊断。

## 最终交付与缺项

- **已通过 CI**。代码提交 `07e4e263477f1269d3d94fd8ce2fdd18b136dec6` 增加冷启动后仅在已登录且本地存在历史时自动尝试恢复线程，再停止空闲进程。没有自动模型轮次。[Native 构建 50637629002](https://github.com/KarlToon-FFAC/wayondroid-ai/actions/runs/50637629002) 已完成，已核实 [APK 与校验文件 ZIP](https://github.com/KarlToon-FFAC/wayondroid-ai/actions/runs/50637629002/artifacts/17370508352) 可下载。未创建 Release。
- **本机签名**。同提交的本地 APK 是 native/dist/AgentOS-Native.apk，versionCode 10213，SHA-256 为 `674361699ed474b39468e04ded7ebcce2f0b777a806a96d972794b2ce6e35270`。签名证书 SHA-256 为 `ccd679bb78bdb4587edf76cf0f7ab4f2f2cc06d72f2b86bcd1b3b9eaacd8be03`。证书与已安装的 0e907b9 一致，CI 每次生成另一份临时证书，不能用于覆盖这台手机。未提交 APK、凭据和测试私钥。
- **已过模拟测试、仍需实机**。Go 管道测试覆盖中断、追加、恢复 ID、登录事件过滤、拒绝 Shell 请求、排除 API Key 账号和非 Terra 标准档。没有把它们计入真实中断或恢复成功。最后阶段无线调试断开，原端口拒绝连接，最后一次确认安装版本为 0e907b9。最新自动恢复与停止、完整进程清场、真实对话中断与追加以及导出文件落盘仍待设备复验。诊断白名单已通过设备端 Activity 输出观察。首次授权失败原因未取得更细粒度证据。
- **后续**。按 [安装验收手册](P0_INSTALL_TEST.md) 完成上述缺项，再验证蜂窝和 Wi-Fi 切换、IPv6、16 KiB 实机、WebSocket 和 Realtime。进入 P0-B 前明确单应用授权、撤回、敏感界面与触摸抢占边界，暂不启用任何真实手机操作工具。
