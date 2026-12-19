# AgentOS 内嵌系统控制台

在 Windows 上使用 JDK 11 或更高版本、Android SDK Platform 33 和 Build Tools 33.0.2 构建。

```powershell
$apk = & .\scripts\agentos\ui\build.ps1 -SdkRoot 'C:\Android\Sdk'
```

脚本输出签名后的 `AgentOS.apk` 路径。默认输出目录位于系统临时目录下的 `agentos-ui`，其中的调试签名密钥供后续更新使用。APK 的包名为 `ai.agentos.console`。

## 控制台与无障碍控制

应用通过内嵌系统中的应用私有目录与守护进程交换 UTF-8 数据。控制台在用户操作后以同目录重命名提交 `request`，首行为命令，任务正文从第二行开始。`response` 提供操作状态和登录期间的设备授权码。`account` 提供账户状态，`chat.jsonl` 提供对话和公开进度，`sessions.json`、`models.json` 和 `weekly.json` 分别提供会话列表、模型设置和可用的周额度。收到设备授权码后可复制并在内嵌系统浏览器中打开 OpenAI 登录页。

从主界面打开无障碍设置并启用「AgentOS 无障碍控制」。离开主界面后，内嵌系统显示可拖动的悬浮球。轻点可打开语音、打字或控制台入口，执行时可停止。默认语音会话模式可在设置中选择。按住说话时，松手立即停止收音。云端模式和播报见[上一级文档](../README.md#桌面操作反馈)。

MCP 的 `annotate_screen` 通过 `annotation.request` 传入文本、圆圈、箭头或自由路径。响应 `annotation.response` 首行为请求 ID，第二行为 `OK` 或 `ERROR`。坐标使用内嵌屏幕像素，颜色可用 `#RRGGBB` 指定。一次最多 16 个标记，路径最多 128 点，默认显示 12 秒，可设为 250–120000 毫秒，空列表会清除标记。标注层允许触摸穿透，审批、权限和 AgentOS 设置界面会清除标注。

文本任务和云端操作的光边来自公开运行状态。云端字幕独立显示在语音岛。`end_voice_session` 通过 `voice.end` 发布单次结束请求，由当前语音会话消费。

## 随包离线识别

运行 python native/prepare.py <工作目录> 获取并校验 ARM64 Vosk 和普通话模型。在 Linux 或 WSL 设置 NDK_LLVM 指向 NDK 的 toolchains/llvm/prebuilt/linux-x86_64，并设置 ZIG 为 Zig 0.13 可执行文件路径。运行以下命令构建 JNI 库。

```sh
sh native/build.sh "$work/package/lib/arm64-v8a"
```

将 PowerShell 环境变量 `AGENTOS_SPEECH_PACKAGE` 设为工作目录下的 `package` 绝对路径，再运行 `build.ps1`。Linux 或 WSL 也可用 `build.sh --with-vosk` 构建离线版本。更新时使用既有签名，密钥和运行时账户数据留在仓库外。部署前可检查 APK 内的 `assets/voice-model.zip`、`lib/arm64-v8a/libvosk.so` 和 `lib/arm64-v8a/libmandarin.so`。

## 后台本地唤醒

在包含 Vosk 的 APK 中开启云端实时语音，再开启「后台唤醒 · 你好多多」。需要麦克风和通知权限。等待唤醒时仅在本地匹配「你好多多」，命中后由现有麦克风前台服务切换至云端持续对话。等待、手动收音和云端收音共用麦克风资源，结束通话后按用户当前设置决定是否恢复等待。

`wake.active` 只在本地等待实际收音时刷新，通话使用独立的 `voice.active`。两者供宿主在后台维持麦克风通道。重启后的自动恢复需要内嵌 Android 13 的特权安装和已保存的用户开关。普通安装通过通知恢复，唤醒启动失败时保留用户设置供重试。详见[特权安装步骤](../README.md#内嵌系统特权安装)。

本地验证可运行 [tests](tests/) 中的触摸状态机、云端按住说话和结束会话测试。系统特权、重启唤醒、实体麦克风与睡眠恢复需要在内嵌系统实测。GPU 后端随宿主构建，测试范围见[实例睡眠与 GPU 实验](../README.md#实例睡眠与-gpu-实验)。

## 屏幕手绘标注

圆圈、路径和箭头使用确定性的笔迹采样与收笔宽度。中文标注使用 [Ma Shan Zheng](https://github.com/google/fonts/tree/main/ofl/mashanzheng)，未修改的原始字体和 [SIL OFL 1.1 许可](res/raw/ma_shan_zheng_license.txt) 随 APK 打包。标注层不接收触摸，旋转屏幕时清除旧标注。
