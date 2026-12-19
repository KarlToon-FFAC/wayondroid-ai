[CmdletBinding()]
param(
    [ValidatePattern('^\d+\.\d+\.\d+$')]
    [string] $Version = '0.179.0',

    [string] $OutputDirectory = (Join-Path ([IO.Path]::GetTempPath()) "agentos-codex-$Version")
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
$tag = "rust-v$Version"
$binaryName = 'codex-aarch64-unknown-linux-musl'
$archiveName = "$binaryName.tar.gz"

$release = Invoke-RestMethod -Uri "https://api.github.com/repos/openai/codex/releases/tags/$tag"
$asset = $release.assets | Where-Object name -eq $archiveName
if ($asset.digest -notmatch '^sha256:([a-f0-9]{64})$') {
    throw "The official release $tag did not publish a SHA-256 digest for $archiveName."
}
$expectedSha256 = $Matches[1]

$output = New-Item -ItemType Directory -Path $OutputDirectory -Force
$staging = New-Item -ItemType Directory -Path (Join-Path $output.FullName ([guid]::NewGuid().ToString()))
$archive = Join-Path $staging.FullName $archiveName
$binary = Join-Path $staging.FullName $binaryName
try {
    Invoke-WebRequest -UseBasicParsing -Uri $asset.browser_download_url -OutFile $archive
    if ((Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash -ne $expectedSha256) {
        throw "SHA-256 mismatch for $archiveName."
    }

    & tar.exe -xzf $archive -C $staging.FullName $binaryName
    if ($LASTEXITCODE -ne 0) {
        throw "Failed to extract $binaryName."
    }

    $header = [byte[]]::new(20)
    $stream = [IO.File]::OpenRead($binary)
    try {
        $headerLength = $stream.Read($header, 0, $header.Length)
    } finally {
        $stream.Dispose()
    }
    # ELF magic, 64-bit little-endian ELF encoding, and EM_AARCH64 (183).
    if ($headerLength -ne 20 -or [BitConverter]::ToString($header, 0, 6) -ne '7F-45-4C-46-02-01' -or
        [BitConverter]::ToUInt16($header, 18) -ne 183) {
        throw 'The extracted binary is not a 64-bit ARM ELF executable.'
    }

    $destination = Join-Path $output.FullName 'codex'
    Move-Item -LiteralPath $binary -Destination $destination -Force
    Write-Output $destination
} finally {
    foreach ($path in @($archive, $binary)) {
        if (Test-Path -LiteralPath $path) {
            Remove-Item -LiteralPath $path -Force
        }
    }
    Remove-Item -LiteralPath $staging.FullName
}
