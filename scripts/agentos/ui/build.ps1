[CmdletBinding()]
param(
    [string] $SdkRoot = $(if ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { $env:ANDROID_HOME }),
    [string] $BuildTools = '33.0.2',
    [string] $Platform = 'android-33',
    [int] $VersionCode = 1,
    [string] $VersionName = '0.1.0',
    [string] $OutputDirectory = (Join-Path ([IO.Path]::GetTempPath()) 'agentos-ui')
)

$ErrorActionPreference = 'Stop'
if (-not $SdkRoot) {
    throw 'Set ANDROID_SDK_ROOT or pass -SdkRoot with the Android SDK path.'
}

function Invoke-BuildTool {
    param([string] $Tool, [string[]] $Arguments)
    & $Tool @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "$(Split-Path -Leaf $Tool) failed with exit code $LASTEXITCODE."
    }
}

$tools = Join-Path $SdkRoot "build-tools/$BuildTools"
$androidJar = Join-Path $SdkRoot "platforms/$Platform/android.jar"
$aapt = Join-Path $tools 'aapt2.exe'
$dex = Join-Path $tools 'lib/d8.jar'
$zipalign = Join-Path $tools 'zipalign.exe'
$sign = Join-Path $tools 'lib/apksigner.jar'
foreach ($required in @($androidJar, $aapt, $dex, $zipalign, $sign)) {
    if (-not (Test-Path -LiteralPath $required -PathType Leaf)) {
        throw "SDK file missing: $required"
    }
}

$out = New-Item -ItemType Directory -Path $OutputDirectory -Force
$buildName = 'build-' + [guid]::NewGuid().ToString('N')
$build = New-Item -ItemType Directory -Path (Join-Path $out.FullName $buildName)
$key = Join-Path $out.FullName 'agentos-debug.keystore'
$apk = Join-Path $out.FullName 'AgentOS.apk'
$classes = Join-Path $build.FullName 'classes'
$resources = Join-Path $build.FullName 'resources.zip'
$compiled = Join-Path $build.FullName 'classes.jar'
$unsigned = Join-Path $build.FullName 'unsigned.apk'
$aligned = Join-Path $build.FullName 'aligned.apk'
$signed = Join-Path $build.FullName 'signed.apk'
$sources = (Get-ChildItem -LiteralPath (Join-Path $PSScriptRoot 'src') -Filter '*.java' -Recurse).FullName

try {
    New-Item -ItemType Directory -Path $classes | Out-Null
    Invoke-BuildTool $aapt @('compile', '--dir', (Join-Path $PSScriptRoot 'res'), '-o', $resources)
    if ($VersionCode -lt 1 -or $VersionName -notmatch '^[a-zA-Z0-9.+_-]+$') {throw 'Invalid version'}
    $manifest = Join-Path $build.FullName 'AndroidManifest.xml'
    $xml = (Get-Content (Join-Path $PSScriptRoot 'AndroidManifest.xml') -Raw) -replace 'android:versionCode="[^"]*"',('android:versionCode="' + $VersionCode + '"') -replace 'android:versionName="[^"]*"',('android:versionName="' + $VersionName + '"')
    [IO.File]::WriteAllText($manifest,$xml)
    Invoke-BuildTool $aapt @('link', '-o', $unsigned, '-I', $androidJar,
        '--manifest', $manifest, $resources)

    Invoke-BuildTool 'javac.exe' (@('--release', '8', '-encoding', 'UTF-8', '-classpath', $androidJar,
        '-d', $classes) + $sources)
    Invoke-BuildTool 'jar.exe' @('cf', $compiled, '-C', $classes, '.')
    Invoke-BuildTool 'java.exe' @('-cp', $dex, 'com.android.tools.r8.D8', '--release', '--min-api', '26', '--lib', $androidJar,
        '--output', $build.FullName, $compiled)
    Invoke-BuildTool 'jar.exe' @('uf', $unsigned, '-C', $build.FullName, 'classes.dex')
    if ($env:AGENTOS_SPEECH_PACKAGE) {
        Invoke-BuildTool 'jar.exe' @('uf', $unsigned, '-C', $env:AGENTOS_SPEECH_PACKAGE, 'assets', '-C', $env:AGENTOS_SPEECH_PACKAGE, 'lib')
    }
    Invoke-BuildTool $zipalign @('-f', '4', $unsigned, $aligned)

    if (-not (Test-Path -LiteralPath $key)) {
        Invoke-BuildTool 'keytool.exe' @('-genkeypair', '-keystore', $key, '-storetype', 'PKCS12',
            '-storepass', 'android', '-keypass', 'android', '-alias', 'agentos-debug',
            '-keyalg', 'RSA', '-keysize', '2048', '-validity', '3650', '-dname', 'CN=AgentOS Debug')
    }
    Invoke-BuildTool 'java.exe' @('-jar', $sign, 'sign', '--ks', $key, '--ks-key-alias', 'agentos-debug',
        '--ks-pass', 'pass:android', '--out', $signed, $aligned)
    Invoke-BuildTool 'java.exe' @('-jar', $sign, 'verify', $signed)
    Move-Item -LiteralPath $signed -Destination $apk -Force
    Write-Output $apk
} finally {
    $expected = Join-Path $out.FullName $buildName
    if ((Resolve-Path -LiteralPath $build.FullName).ProviderPath -eq $expected) {
        Remove-Item -LiteralPath $build.FullName -Recurse -Force
    }
}
