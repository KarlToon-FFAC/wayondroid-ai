# P0 安装与真机测试手册

适用范围：本 Fork 的免 Root Wayondroid 基线（不修改产品代码），目标手机 Android 14 / Snapdragon 8 Gen 3（以现场读取为准）。上游是 Alpha，仅在少数设备上验证；本手册根据当前仓库的 README、Gradle 配置、CI 和 ROM 工具编写，未在目标真机上实跑。若构建或启动失败，按证据记录阻塞点，不要 Root 或刷机。

## 1. 准备：Windows 11 + WSL2 Ubuntu 22.04

建议在 WSL2 的 Linux 文件系统中编译，而不是用 Windows 原生 Android SDK / NDK。当前 tawcroot/build.sh 与 GPU 脚本直接使用 NDK 的 linux-x86_64 工具链；Windows 构建不是现有脚本验证的路径。手机需要 64 位 ARM Android、足够空闲内存和存储（镜像 + .vrom + 解包后的 rootfs + Guest 数据；至少预留数 GB，建议 10 GB 以上再开始）。不需要解锁 Bootloader、手机 Root 或修改内核。

在 WSL2 Ubuntu 终端执行以下命令（sudo 仅用于 PC/WSL 安装构建依赖，不涉及手机提权）：

```bash
sudo apt update
sudo apt install -y git curl unzip ca-certificates openjdk-17-jdk python3 build-essential
git clone -b agentos/p0-baseline https://github.com/KarlToon-FFAC/wayondroid-ai.git
cd wayondroid-ai
git rev-parse HEAD
java -version
export ANDROID_HOME="$HOME/Android/Sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
```

项目 Gradle Wrapper 固定 Gradle 9.8.0；AGP 9.4.1，compileSdk 37、minSdk 26、CMake 3.22.1。这里不指定一个猜测的 NDK 版本：使用项目 AGP 选择/要求的 NDK，并保存实际版本。如果本机已有 CI 兼容的 Linux SDK，可用它的路径。确认代理/网络能够访问 Google Maven、Gradle、SDK 和 GitHub 等服务。

### 构建 Debug APK（先不构建 GPU 后端）

项目已经有 scripts/ci/setup-android-sdk.sh，按其方式安装 CLI 工具和 CMake，并接受 Android SDK 许可证（运行前请确认接受其协议；不接受则手动配置合规 SDK）。

```bash
chmod +x gradlew scripts/ci/setup-android-sdk.sh tawcroot/build.sh
ANDROID_SDK_NATIVE=true bash scripts/ci/setup-android-sdk.sh
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --install "platforms;android-37.0" "build-tools;37.0.0"
./gradlew :app:assembleDebug
```

若 SDK 37 未列出或依赖下载失败，先查看 sdkmanager --list、AGP/Gradle 输出和网络错误；不要为了绕过构建而擅自降级 compileSdk 或修改依赖。Gradle 通常会请求缺失的 NDK；若失败，按照错误提示安装匹配的 ndk;<版本>，记录版本，重新执行同一命令。

预期输出：

```text
app/build/outputs/apk/debug/app-debug.apk
```

核查产物（本阶段 GPU 库缺失不代表软件渲染基线失败）：

```bash
sha256sum app/build/outputs/apk/debug/app-debug.apk
unzip -l app/build/outputs/apk/debug/app-debug.apk | grep -E 'lib/arm64-v8a/lib(vine_helper|tawcroot|binderd|vine_wl|vine_runtime)\.so'
```

APK 当前 Debug 包名为 com.hexadecinull.vineos.debug；版本为 0.1.0-alpha-debug。保留上游包名和签名配置，避免首测掺入产品改造。本仓的原 CI 配置为 .gitlab-ci.yml。本分支另有 [.github/workflows/agentos-p0-build.yml](../../.github/workflows/agentos-p0-build.yml)，会在匹配源码改动/工作流改动的 push 时自动构建并验证软件渲染基线 APK，成功后通过 GitHub Pre-release 发布。优先从 [Releases](https://github.com/KarlToon-FFAC/wayondroid-ai/releases) 选择成功发布的 P0 预发行包和 SHA256SUMS.txt，或从相应 [Actions](https://github.com/KarlToon-FFAC/wayondroid-ai/actions) 下载 artifact。构建失败则无新 Release。云端 Debug 签名可能因不同 runner 而变化；后续覆盖安装若发生签名冲突，先保留必要 Guest 数据，再决定是否卸载旧版。不在仓库提交签名密钥。

## 2. 准备 Android 13 VANILLA ROM

第一轮只用上游明确支持的 LineageOS 20（Android 13 / API 33）waydroid_arm64_only VANILLA 镜像，不使用普通 Android Studio AVD 镜像，不先接入 Google 账号。

官方 OTA 元数据：

- System VANILLA: https://ota.waydro.id/system/lineage/waydroid_arm64_only/VANILLA.json
- Vendor MAINLINE: https://ota.waydro.id/vendor/waydroid_arm64_only/MAINLINE.json

打开两个 JSON，选择匹配的 arm64-only LineageOS 20 system 和对应 vendor 镜像，使用其中的下载 URL，按提供的 SHA-256 校验下载文件；若 OTA 已变更到不同 Android 版本，不要直接当作 Android 13 使用。保存实际下载 URL、版本、SHA-256；如镜像已不可获取，记录阻塞并找到对应的官方历史构建。不要从未知第三方下载系统镜像。

将下载的两个 ZIP 分别解压到同一目录，得到 system.img 与 vendor.img。例如目录为 ~/wayondroid-rom-images（把示例 ZIP 文件名换成实际下载路径）：

```bash
mkdir -p "$HOME/wayondroid-rom-images"
unzip /path/to/system.zip -d "$HOME/wayondroid-rom-images"
unzip /path/to/vendor.zip -d "$HOME/wayondroid-rom-images"
ls -lh "$HOME/wayondroid-rom-images"/{system,vendor}.img
python3 rom/package_vrom.py --kind waydroid "$HOME/wayondroid-rom-images" waydroid-lineage20-vanilla.vrom --name "Waydroid LineageOS 20 VANILLA" --android-version 13 --api-level 33
sha256sum waydroid-lineage20-vanilla.vrom
```

该项目使用自己的 .vrom（manifest.json、system.img、vendor.img），不能仅把系统 ZIP 改名。

## 3. 安装到手机

可直接通过 Windows 文件资源管理器（WSL 项目目录执行 explorer.exe .）、USB MTP 或其他可信文件传输方式，将以下两个文件传到手机 Download 目录：

- app/build/outputs/apk/debug/app-debug.apk
- waydroid-lineage20-vanilla.vrom

在手机文件管理器点 APK 安装，按系统提示仅对本次可信文件来源授权，完成后关闭不必要的未知来源安装权限。

也可以用 Windows 官方 Android SDK Platform-Tools 的 adb.exe 安装。手机仅开启开发者选项和 USB 调试，连接电脑并明确确认调试授权：

```powershell
adb devices
adb install -r "C:\path\to\app-debug.apk"
adb shell pm path com.hexadecinull.vineos.debug
```

ADB 调试不是 Root；无需执行 adb root、su 或任何刷机/改内核命令。测试结束后可关闭 USB 调试。若使用 WSL ADB，需额外解决 USB 转发；首测推荐使用 Windows ADB 或直接手动安装。

## 4. P0A：软件渲染启动与交互

1. 打开 Wayondroid，进入 ROMs 页，导入上述 .vrom。
2. 新建实例；使用免 Root/rootless 路径（Waydroid 类型镜像），GPU acceleration 如有开关先关掉；使用保守的分辨率（例如 720p/30 fps，如果配置提供选项）和 RAM 预算（例如 3 GB，按实际空闲内存调整）。
3. 点击启动，首次启动需要解包和编译应用，可能用数分钟；记录开始与进入桌面的时间。若卡死，先保存日志，然后正常停止/重启一次，不反复盲目重建。
4. 在 Guest 内解锁、打开 Settings、查看 About phone 中的 Android 版本，测试返回/Home/滑动/输入文本，打开可用的浏览器或网络功能验证联网。
5. 正常停止实例、重新启动，验证 Guest 内新设定是否保留、宿主系统是否仍正常。
6. 最低通过：未 Root 宿主机正常安装，至少一次进入可交互 Guest 桌面，能停止并再次启动。未通过时记录 FAIL/BLOCKED，不继续升级 ROM 或安装 Agent。

## 5. P0B：实例后台与恢复

- 连续完成 3 轮启动 / 进入桌面 / 停止。
- 切换回主系统（不要直接杀进程），5 分钟后返回，确认 Guest 实例未重启、状态可恢复。
- 另一轮锁屏 5 分钟后恢复，检查是否出现进程被杀、黑屏、触摸失效或任务停止。
- 检查 Android 电池优化／厂商后台限制；仅通过正常设置授予必要的后台运行许可，不依赖宿主 Root 或禁用 SELinux。
- 若后台被杀，记录当时内存、宿主日志及设置，不把“能从头重新启动”误作后台持续运行成功。

## 6. P0C：GPU 加速（仅 P0A 通过后）

当前 README 明确 GPU 为实验性，且 scripts/gpu/build-gpu.sh 需要先预编译 gfxstream、Mesa/kumquat 相关 native 库；普通 assembleDebug 不保证包含 GPU 实现。脚本要求 Linux NDK、meson、ninja、pkg-config、cargo、Rust aarch64-linux-android target 等，并通过 deps/deps.list 固定第三方依赖。使用满足各依赖项目版本要求的工具（Ubuntu 22.04 自带的 Meson 可能过旧；以构建报错/依赖要求为准）。先安装官方 Rust 工具链并添加目标：

```bash
rustup target add aarch64-linux-android
# 确认 PATH 中有满足版本要求的 meson, ninja, pkg-config, cargo
bash scripts/gpu/build-gpu.sh
./gradlew :app:assembleDebug
unzip -l app/build/outputs/apk/debug/app-debug.apk | grep -E 'lib/arm64-v8a/lib(gfxstream_backend|vine_kumquat|vine_vk_gfxstream|c\+\+_shared)\.so'
```

重新安装同一 Debug 包（保持签名相同）后，启用实例 GPU 选项，重复 P0A；与软件渲染在同分辨率、同场景下对照。

验收 GPU workload 必须记录实际 GLES/Vulkan renderer（确认不是 llvmpipe/lavapipe/SwiftShader 等软件渲染）、帧率、内存、温度和花屏/崩溃结果。功能通过不代表游戏性能通过。不要使用在线多人游戏进行自动化对抗测试。

## 7. P0D：应用、Google Play 与 Agent 的最小可行性（非首轮启动门槛）

在 P0A 稳定后，可创建独立测试实例，按同样步骤选择官方 GAPPS system（https://ota.waydro.id/system/lineage/waydroid_arm64_only/GAPPS.json），保留原 VANILLA 实例对照。使用非关键测试资料/账号，验证 Play Store 界面、安装普通 64 位 APK、GLES/Vulkan 测试及应用兼容性；不声明设备认证或 Play Integrity 已通过。

再验证适配 Guest Android 版本和 ABI 的 Agent Harness（例如 Termux + Codex 或独立 Android 包），测试简单命令、截取 Guest 画面与点击 Guest Settings。不得操作/扫描宿主私人数据；如登录、命令执行或 CUA 不工作，单独记录阻塞。不要在公开 Issue、commit 或截图中放入凭据。

## 8. 日志与结果模板

Windows ADB 可采集宿主设备基础信息（必要时使用设备连接后的 adb shell）：

```powershell
adb shell getprop ro.product.model
adb shell getprop ro.build.version.release
adb shell getprop ro.product.cpu.abilist
adb shell uname -a
adb shell dumpsys package com.hexadecinull.vineos.debug
adb logcat -d -v threadtime > p0-logcat.txt
```

优先使用 Wayondroid 自身的日志/诊断界面（如可用）和相关时段 logcat。宿主日志可能包含其他应用的内容或个人信息，先本地审查脱敏，仅分享与故障相关的片段。可随测试保存 Guest 屏幕截图，但不得包含真实账号、token、二维码等敏感信息。

| 项目 | 记录 |
|---|---|
| 目标设备 / Android / 内核 / ABI | |
| Git commit SHA / APK SHA-256 / NDK 与 SDK 版本 | |
| ROM system/vendor 版本与 SHA-256 | |
| P0A 安装 / 首次启动 / 桌面交互 / 重启 | PASS / FAIL / BLOCKED + 耗时及证据 |
| P0B 三轮启动 / 后台 / 锁屏 | PASS / FAIL / BLOCKED + 证据 |
| P0C GPU renderer / 场景 / FPS / 内存 / 温度 | PASS / FAIL / BLOCKED + 证据 |
| P0D App / Play Store / Agent（后续） | NOT RUN / PASS / FAIL / BLOCKED |
| 最早失败步骤、错误日志、复现方式 | |
| 下一步 | |

P0 优先复现上游现有能力，不在首轮改动源码。若验证发现环境问题，先修最小阻塞并保存基线对照，然后再推进其他需求。
