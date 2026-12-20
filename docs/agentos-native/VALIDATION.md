# P0-A 阶段验收记录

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
