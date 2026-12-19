# AgentOS Guest 控制台

在 Windows 上使用 JDK 11 或更高版本、Android SDK Platform 33 和 Build Tools 33.0.2 构建。

```powershell
$apk = & .\scripts\agentos\ui\build.ps1 -SdkRoot 'C:\Android\Sdk'
```

脚本输出签名后的 `AgentOS.apk` 路径。默认输出目录位于系统临时目录下的 `agentos-ui`，其中的调试签名密钥供后续更新使用。APK 的包名为 `ai.agentos.console`。

应用通过内嵌系统中的应用私有目录与 Agent 守护进程交换 UTF-8 文本。用户点击操作后，应用以同目录重命名提交 `request`，首行是 `login`、`status`、`task`、`stop` 或 `newchat`，任务正文从第二行开始。`account` 提供账户状态，`chat.jsonl` 提供对话和公开的活动进度。`response` 提供操作状态以及登录期间的设备验证码。打开应用时只读取这些文件。收到验证码后可复制并在内嵌系统浏览器中打开 OpenAI 登录页。

从主界面打开无障碍设置并启用「AgentOS 无障碍控制」。离开主界面后，内嵌系统显示可拖动的 AgentOS 浮球。轻点浮球可输入任务或停止任务。点麦克风开启持续会话，长按使用本地识别，松手停止收音。首次使用需要麦克风权限。云端模式、播报和隐私说明见[上一级文档](../README.md)。

## 随包离线识别

运行 python native/prepare.py <工作目录> 获取并校验 ARM64 Vosk 和普通话模型。在 Linux 或 WSL 设置 NDK_LLVM 指向 NDK 的 toolchains/llvm/prebuilt/linux-x86_64，并设置 ZIG 为 Zig 0.13 可执行文件路径。运行以下命令构建 JNI 库。

```sh
sh native/build.sh "$work/package/lib/arm64-v8a"
```

将 PowerShell 环境变量 AGENTOS_SPEECH_PACKAGE 设为工作目录下的 package 绝对路径，再运行 build.ps1。更新 APK 要保留原输出目录中的签名密钥，切勿提交密钥或运行时账户数据。
