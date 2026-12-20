# P0-A 安装与验收

## 手机最短路径

1. NX721J 已装独立的 AgentOS Native 本地测试版。保留它即可。其他测试机从 [Native 构建记录](https://github.com/KarlToon-FFAC/wayondroid-ai/actions/workflows/agentos-native-build.yml?query=branch%3Aagentos%2Fnative-runtime) 下载成功运行的 ARM64 Artifact，解压，核对 SHA256SUMS.txt 和 BUILD_INFO.txt 后安装 AgentOS-Native.apk。下载 Actions 产物通常需要在浏览器登录 GitHub。测试证书会变化，不要用异签名 CI 包覆盖已有会话。无需安装 Wayondroid、额外 ROM、Shizuku 或授权无障碍。
2. 若 VPN 只接管已选应用，勾选 AgentOS Native 和完成登录的浏览器，重新连接。打开应用按「开始基础自检」。检查系统联网、两个站点 TLS、Codex 版本、工具注册及模型列表。自检不发送模型消息。模型目录也可来自本地缓存。
3. 若未登录，点「获取设备码」，点「打开授权页」，确认浏览器位于 auth.openai.com，使用自己的 ChatGPT 账号授权。验证码只在手机和官方授权页使用，勿发给他人。切回应用等待结果并检查「账户状态」。浏览器显示完成并不能替代本机 account/read。
4. 点「验证对话」会发送一次短文本，使用账户额度。测试模型固定为 GPT-6.1 Terra 标准档，不可用时停止。收到回复后点「停止所有进程」，再点「恢复」验证线程。另测中断时，在允许消耗测试额度的前提下发送可持续输出的任务，生成中点「中断」。追加需在当前轮次未结束时输入文字点「追加」。
5. 点「导出脱敏结果」并在系统选择器中保存。反馈时只提供失败步骤、数字耗时、固定错误码、构建版本和网络类型。不要提供应用数据目录、账号、验证码、截图、原始 logcat 或对话正文。

## 分层验收

|编号|检查|期望证据|
|---|---|---|
|1|独立构建|Native workflow 成功，清单摘要与签名通过|
|2|共存|系统中同时存在 ai.agentos.nativeprobe 和原 Wayondroid 包|
|3–5|无 Root、Shizuku 和 Guest 依赖|子进程与普通应用同 UID。无提权接口、无 Guest 启动命令，代码与进程表分开核查|
|6|Go Daemon|child_started 后 private_runtime_ok，文件锁、临时文件与原子替换通过|
|7|固定 Codex|codex_version_ok 严格匹配 codex-cli 0.179.0|
|8|分开测 DNS、HTTPS|系统解析及 HTTPS，Go 直接 DNS，Go 经认证本机通道访问两个站点的 TLS。需额外覆盖蜂窝、IPv6、断网恢复|
|9–10|App Server 与 initialize|子进程存在，app_server_initialized，返回的 CODEX_HOME 匹配|
|11–12|MCP 与 tools/list|mcp_initialized、mcp_tools_list_ok。Codex 注册另看 codex_mcp_registered|
|13|设备登录|chatgpt_authenticated，未复制旧环境授权|
|14|模型列表|model_list_ok，不等价于账号可真实调用所有型号|
|15|真实文本|turn_started、首个文本、turn_completed。核对真实回复，流式及用量通知分别取证|
|16|无副作用工具|mcp_native_status_ok，另核对经 Codex 中转的 codex_mcp_native_status_ok。此为显式 RPC，不能冒充模型自主选用工具|
|17|终止当前轮次|turn_interrupted，不以关闭进程代替|
|18|恢复|同一私有目录内原 ID 经 thread/resume 校验成功。可追加对照提问测语义记忆|
|19|停机|stopped 后不再有此 UID 的运行时子进程。界面进程可以保留|
|20|脱敏导出|导出文件仅含平台、步骤、状态码、耗时，不能出现认证码和聊天内容|

## 开发侧复测

在已确认的原生测试应用上使用无线调试，不经 ADB 启动任何 Harness。进程和固定诊断按当前安装包查询，不硬编码路径、设备或 UID。只使用下列命令的目标输出。

```powershell
adb devices -l
adb shell dumpsys activity ai.agentos.nativeprobe/.MainActivity | Select-String 'NativeProbe '
adb shell ps -A -o USER,PID,PPID,NAME | Select-String 'ai.agentos.nativeprobe|libagentosd.so|libcodex.so|libagentosmcp.so'
```

敏感诊断不自动上传。CI 没有手机、账号或真实模型权限，模拟测试不可替代各项设备验收。
