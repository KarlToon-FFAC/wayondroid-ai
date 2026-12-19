# P0 安装与真机测试手册

适用范围：本 Fork 的免 Root Wayondroid 基线和宿主升级验证，目标手机 Android 14 / Snapdragon 8 Gen 3（以现场读取为准）。当前真机结果见 P0C，未覆盖全部 ROM、机型和版本。若构建或启动失败，按证据记录阻塞点，不要 Root 或刷机。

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

### 本地构建 Debug APK（软件渲染基线）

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

### GitHub Actions 构建与覆盖更新

[P0 APK 工作流](../../.github/workflows/agentos-p0-build.yml) 在匹配路径的分支推送和手动运行时都会编译 ARM64 GfxStream。发布前逐个检查 Voice 和 Debug 宿主 APK，在 `lib/arm64-v8a/` 下必须有非空的 `libgfxstream_backend.so`、`libvine_vk_gfxstream.so`、`libvine_kumquat.so`、`libc++_shared.so`。构建或校验失败则不发布。

1. 从同一次 [预发布](https://github.com/KarlToon-FFAC/wayondroid-ai/releases) 下载宿主 APK、`SHA256SUMS.txt` 和 `BUILD_INFO.txt`，核对校验值及 `gpu_backend=experimental arm64 GfxStream`。
2. Voice（`com.hexadecinull.vineos.voice`）选 `wayondroid-ai-p0-voice.apk`，Debug（`com.hexadecinull.vineos.debug`）选 `wayondroid-ai-p0-debug.apk`。覆盖前核对已安装包与更新包的签名证书，签名冲突时停止更新并保留实例。
3. 对已开启加速的实例，记录更新前的设置和 renderer。覆盖安装后检查原实例、数据和开关，重启实例并按 P0C 复测。仅更新内嵌系统的 `AgentOS.apk` 不涉及宿主图形库。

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

使用 CI 宿主包可直接进行下方的实例验证。本地构建时，先运行 `scripts/gpu/build-gpu.sh` 编译 GfxStream、Mesa 和 kumquat。单独执行 `assembleDebug` 不会编译这些库。脚本要求 Linux NDK、meson、ninja、pkg-config、cargo、Rust aarch64-linux-android target 等，并通过 deps/deps.list 固定第三方依赖。使用满足各依赖项目版本要求的工具（Ubuntu 22.04 自带的 Meson 可能过旧；以构建报错/依赖要求为准）。先安装官方 Rust 工具链并添加目标：

```bash
rustup target add aarch64-linux-android
# 确认 PATH 中有满足版本要求的 meson, ninja, pkg-config, cargo
bash scripts/gpu/build-gpu.sh
./gradlew :app:assembleDebug
unzip -l app/build/outputs/apk/debug/app-debug.apk | grep -E 'lib/arm64-v8a/lib(gfxstream_backend|vine_kumquat|vine_vk_gfxstream|c\+\+_shared)\.so'
```

本地构建时先安装同签名的 Debug 包。启用实例 GPU 选项，重复 P0A；与软件渲染在同分辨率、同场景下对照。

验收 GPU workload 必须记录实际 GLES/Vulkan renderer（确认不是 llvmpipe/lavapipe/SwiftShader 等软件渲染）、帧率、内存、温度和花屏/崩溃结果。功能通过不代表游戏性能通过。不要使用在线多人游戏进行自动化对抗测试。

### Adreno 750 应用启动回归

测试时同时观察宿主 GPU 服务、内嵌系统的 `system_server` 和应用进程。只要进程重启、卡在启动页、视频黑屏或合成图层不再提交新帧，就要单独记录。禁止通过自动同意权限、清除数据或改为软件渲染来判定通过。

- 对已知 Android 13 ARM64 镜像，先核实仅有一个已停止的 Voice 实例。若日志命中下述缓存或纹理释放崩溃，可执行 `python -B scripts/agentos/host/hwui_compat.py -t <transport-id> <instance-uuid>`。工具只接受已知 SHA-256 及对应旧补丁，校验并保留实例内的 `rootless/libhwui.original`，再次运行会核对备份。恢复时停止实例，在同一命令后加 `--restore`。仅替换内嵌系统的 `system/lib64/libhwui.so`，不修改手机系统。宿主 APK 不包含这份 ROM 库。重导镜像后需重新判断是否命中。
- 小红书（`com.xingin.xhs`）冷启动后等待首屏，再滚动并返回。用内嵌系统的 `dumpsys gfxinfo com.xingin.xhs` 确认渲染帧数增长，检查崩溃日志是否仍出现 `BlobCache::clean` 和 `ShaderCache::onVkFrameFlushed`。仅进程存活、窗口获得焦点或零帧都不能算通过。
- 抖音（`com.ss.android.ugc.aweme`）检查视频主体有图像、连续帧变化、上下切换后仍在播放。弹幕、进度条和 HWUI 帧数不能代替视频层证据。用内嵌系统的 `dumpsys SurfaceFlinger --latency "<图层>"` 检查视频时间戳，切换后重新定位图层。检查是否出现 `Failed to create ColorBuffer`、`format:21`、`dequeueBuffer failed`。
- 游戏测试使用官方渠道的免费单机游戏，记录版本、签名、场景和时长。核对游戏的 GL 图层及切出再切回后的画面。在显示窗口可见、持续运动时运行 `python -B scripts/agentos/host/gpu_frames.py -t <transport-id> --seconds 5` 统计宿主呈现间隔。该工具只读，结果包含静止时间，最活跃一秒和屏幕刷新率均不能代替全程平均值。
- 应用宝（`com.tencent.android.qqdownloader`）重复冷启动，核对内嵌系统中 `dumpsys activity processes` 的守护进程 PID 和对应 `/proc/<pid>/cmdline` 首项。预期为 `com.tencent.android.qqdownloader:daemon`，并确认不再出现 `can only access daemon proxy from daemon process`。此项同时覆盖软件渲染。
- 在 Wayondroid 前台验证双音量键启动和结束语音，分别测试同时按下、错开约 200 毫秒且两键重叠、切换窗口时松键后再次触发。单键应正常调节音量。遇到权限或审批窗口时不应自动开麦。

### 本地真机记录和已知边界

2026-12-19，NX721J / Android 14，内嵌 Android 13 ARM64，ANGLE + Virtio-GPU GFXStream (Adreno 750)，应用 HWUI 为 Skia Vulkan。使用同签名增量宿主包和原有实例验证。宿主与内嵌系统的 GPU 补丁在本地预编译库上做等效验证，完整 Linux 源码构建的产物需重新验收。

| 故障 | 修复及验证 |
| --- | --- |
| 小红书在 Vulkan 缓存清理时崩溃 | 按 [LineageOS 的 BlobCache 修复](https://github.com/LineageOS/android_frameworks_native/commit/4fcb1c332773ff5e650965868cdfa6afee09dc6d) 在缓存失效时重置字节计数，另加空容器保护，保留随机淘汰和着色器缓存。 |
| 小红书切出后在 `DeferredLayerUpdater::destroyLayer` 崩溃 | 参考 [Android 15 的 AutoBackendTextureRelease](https://android.googlesource.com/platform/frameworks/base/+/android-15.0.0_r3/libs/hwui/AutoBackendTextureRelease.cpp)，将引用计数增加移到创建纹理图像之前，覆盖创建失败时同步回调的情况。新包上小红书 9.59.0 与应用宝 9.3.2 切换并滚动六次，两个主进程 PID 保持不变。小红书 HWUI 帧数由 24 增至 344。仍需长时间验证视频图层反复创建和销毁。 |
| 应用宝启动触发 GPU 服务退出，或应用进程重启 | GfxStream 04 对创建视图时的失效 VkImage 返回错误和空结果。Mesa 06 在外部同步已关闭的 Android kumquat 路径上消费等待信号量并等待队列完成，避免 `QueueSignalReleaseImageANDROID failed: -8`。此同步方式可能增加延迟。小红书与应用宝连续切换六次，两个应用及系统进程保持不变，帧数增长。 |
| 抖音创建 1024×576 YV12 缓冲区触发 GPU 服务退出 | gralloc 保留 CPU 访问的 YV12/NV12 平面，需采样时另建 RGBA 纹理，CPU 写入完成后转色上传。仅拒绝分配会出现弹幕正常但画面黑屏。首轮实测视频层约 29.5 帧/秒，切换后画面持续变化。采用 BT.601 限幅转换，未验证 HDR、广色域或硬件视频解码。 |
| 哔哩哔哩冷启动 ANR | 原始启动记录 5689 ms。缺少生成的 linker 配置时，为 `installd` 及子进程补充 ART 和 statsd 等库目录，使 `dex2oat64` 能加载依赖。在此实例内单独执行 `cmd package compile -m speed -f tv.danmaku.bili` 用时约 219 秒，确认编译状态为 `speed`。两次启动 3807/3756 ms，播放中帧数从 236 增至 1295，视频区域变化。单次采样仍有 36.91% 慢帧。此数据在用户卸载前取得，重新安装不保留该编译状态，未默认全量预编译。 |
| 神庙逃亡 2 在 Unity 初始化阶段收到 SIGSYS | 结合 [BDWGC 暂停线程的实现](https://github.com/bdwgc/bdwgc/blob/master/pthread_stop_world.c) 验证 `rt_sigsuspend` 的临时信号掩码，保留运行时使用的 SIGSYS。独立测试连续唤醒 16 次。7.3.2 真机出现 `PlayerInitEngineGraphics OK`，登录页切出至抖音再切回，进程不变，Unity 图层约 30 帧/秒。未登录，未测试实际关卡。 |

最终本地包保留 Adreno 750 加速。抖音 41.6.0 的视频图层一次采样为 127 帧、约 30.1 帧/秒，切换后有连续变化的画面。个别内容的中心像素在采样期间保持不变。部分应用仍有掉帧和 `VulkanManager::swapBuffers(): Failed to get semaphore Fd` 日志。外部同步保持关闭，未验证持续 60 帧/秒。

### 卸载应用与系统重启回归

1. 先从内嵌系统的 `logcat -b crash`、`logcat -b events`、`/data/system/dropbox` 确认第一个异常。2026-12-19 16:42:34.528，哔哩哔哩已被移除，`system_server` 在处理 `UID_REMOVED` 时因 [NetworkStatsService.deleteKernelTagData](https://android.googlesource.com/platform/packages/modules/Connectivity/+/c62261f140/service-t/src/com/android/server/net/NetworkStatsService.java) 对空 BPF 表执行 `forEach` 而退出。稍后 SurfaceFlinger 的 `DEAD_OBJECT` 为后续故障。
2. 仅对匹配的 Android 13 展开式 APEX，按 [工具说明](../../scripts/agentos/README.md#卸载回归) 在已停止实例内应用 `networkstats_compat.py`。逐项判空五张内核统计表，可用表和用户态清理保持原样。此补丁保存在原实例，单独安装宿主 APK 不会写入 ROM。
3. 另一次开机卡死的 watchdog 栈显示，窗口管理与应用管理线程各自持锁等待对方。按 [Android 14 内核 binder_thread_read](https://android.googlesource.com/kernel/common/+/refs/heads/android14-6.1/drivers/android/binder.c#4925) 的行为，在读请求开始时固定进程队列读取资格。防止回复完成后同批插入无关调用，保留线程自己的嵌套事务。ARM64 版 `static_binder_check` 在原版第 43 步失败，修复版连续三次以成功码 42 退出。
4. 同签名覆盖更新后核对两个 ROM 补丁摘要，启动同一实例。用临时空应用连续安装和卸载三次，另从「设置 → 应用信息 → 卸载」确认一次。每轮等待异步广播完成并检查包列表、`service check netstats` 和系统进程。实测四次均移除成功，首次复用哔哩哔哩原应用 ID 10136，`system_server`、`zygote64`、`surfaceflinger` 分别保持 16535、16369、16406，未新增崩溃或 watchdog 重启。未重新安装用户已卸载的应用。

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
| 宿主升级前后版本 / 实例数据 / GPU 开关 / renderer | PASS / FAIL / BLOCKED + 证据 |
| P0C GPU renderer / 场景 / FPS / 内存 / 温度 | PASS / FAIL / BLOCKED + 证据 |
| P0D App / Play Store / Agent（后续） | NOT RUN / PASS / FAIL / BLOCKED |
| 最早失败步骤、错误日志、复现方式 | |
| 下一步 | |

P0 优先复现上游现有能力，不在首轮改动源码。若验证发现环境问题，先修最小阻塞并保存基线对照，然后再推进其他需求。
