# 在 AgentOS Guest 中运行 Codex CLI

在仓库根目录运行以下 PowerShell 命令。脚本从 [OpenAI Codex GitHub Release](https://github.com/openai/codex/releases/tag/rust-v0.179.0) 下载 Linux ARM64 musl 版 Codex 0.179.0，校验归档的 SHA-256 和二进制的 ELF 架构，并打印可用于部署的本地文件路径。

```powershell
$codex = & .\scripts\agentos\codex\download-codex.ps1
```

也可以从 [OpenAI 官方 npm 平台包](https://registry.npmjs.org/@openai%2Fcodex/0.179.0-linux-arm64) 提取同版本的 ARM64 musl 二进制。以下命令在 Windows 上下载 Linux 平台包，并在系统临时目录中提取 `codex`。

```powershell
$stage = New-Item -ItemType Directory -Path (Join-Path ([IO.Path]::GetTempPath()) ([guid]::NewGuid().ToString()))
$package = npm.cmd pack '@openai/codex@0.179.0-linux-arm64' --ignore-scripts --json --pack-destination $stage.FullName | ConvertFrom-Json
if ($LASTEXITCODE -ne 0) { throw 'npm pack failed' }
$archive = Join-Path $stage.FullName $package[0].filename
$member = 'package/vendor/aarch64-unknown-linux-musl/bin/codex'
tar.exe -xzf $archive -C $stage.FullName $member
if ($LASTEXITCODE -ne 0) { throw 'Codex extraction failed' }
$codex = Join-Path $stage.FullName $member
```

将 `$codex` 作为 `scripts/agentos/deploy.py` 的 `--codex` 参数，MCP 可执行文件作为 `--mcp` 参数。部署脚本会将它们与启动脚本、默认配置一同放到 Guest 的 `/data/local/tmp/agentos`。在 Guest Shell 中验证启动和 MCP 注册。

```sh
/system/bin/sh /data/local/tmp/agentos/run-codex.sh --version
/system/bin/sh /data/local/tmp/agentos/run-codex.sh mcp list
```

启动脚本使用 `/data/local/tmp/agentos/codex-home` 保存 Codex 的配置和状态，并以 Guest 内的 `agentos-mcp` 作为 stdio 服务。首次运行时从部署目录复制默认配置到 `codex-home/config.toml`，以后可在该文件中调整 Codex 设置。
