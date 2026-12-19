# Build a parallel host from the developer's own debug runtime and new source.
param([Parameter(Mandatory=$true)][string]$Work,[Parameter(Mandatory=$true)][string]$Sdk)
$ErrorActionPreference='Stop'
$Work=(Resolve-Path $Work).Path
$base=Join-Path $Work 'vineos-debug-base.apk'
if ((Get-FileHash $base).Hash -ne 'E63BAFB5406F239EA41519951AEA48F2AC44C7767E2F4BD4E399B6217768EF93') {throw 'Unknown baseline'}
$apktool=Join-Path $Work 'apktool_3.0.3.jar'
$bt=Join-Path $Sdk 'build-tools/33.0.2'
$jar=Join-Path $Sdk 'platforms/android-33/android.jar'
$src=Join-Path $PSScriptRoot '../../../app/src/main/java/com/hexadecinull/vineos/voice'
$dir=Join-Path $Work ('host-'+[Guid]::NewGuid().ToString('N'))
$null=New-Item -ItemType Directory $dir,"$dir/classes","$dir/dex"
function Invoke-VoiceBuild([string]$Exe,[string[]]$Arguments) {
    & $Exe @Arguments
    if ($LASTEXITCODE -ne 0) {throw "Failed to run $Exe"}
}
Invoke-VoiceBuild java @('-jar',$apktool,'d','--no-src',$base,'-o',"$dir/source")
Invoke-VoiceBuild python @('-B',"$PSScriptRoot/running_card.py",$apktool,"$dir/source")
$file="$dir/source/AndroidManifest.xml"
$text=(Get-Content $file -Raw).Replace('com.hexadecinull.vineos.debug','com.hexadecinull.vineos.voice').Replace('android:label="@string/app_name"','android:label="Wayondroid Voice"')
$text=$text.Replace('    <application',@"
    <uses-permission android:name="android.permission.RECORD_AUDIO"/>
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MICROPHONE"/>
    <uses-feature android:name="android.hardware.microphone" android:required="false"/>
    <application
"@)
$header=@"
        </activity>
        <provider android:name="com.hexadecinull.vineos.voice.VoiceBridge" android:exported="false" android:authorities="com.hexadecinull.vineos.voice.voicebridge"/>
        <service android:name="com.hexadecinull.vineos.voice.MicrophoneSession" android:foregroundServiceType="microphone" android:exported="false"/>
        <activity android:name="com.hexadecinull.vineos.voice.VoiceEntry" android:exported="true" android:theme="@android:style/Theme.Material.Light.NoActionBar">
"@
$pos=$text.IndexOf('<intent-filter>')
if ($pos -lt 0 -or $text.Substring(0,$pos) -notmatch 'vineos.MainActivity') {throw 'Unexpected host entry point'}
Set-Content $file ($text.Insert($pos,$header)) -Encoding utf8NoBOM
Invoke-VoiceBuild javac (@('-encoding','UTF-8','--release','8','-classpath',$jar,'-d',"$dir/classes") + (Get-ChildItem "$src/*.java").FullName)
Invoke-VoiceBuild jar @('cf',"$dir/voice.jar",'-C',"$dir/classes",'.')
Invoke-VoiceBuild java @('-cp',"$bt/lib/d8.jar",'com.android.tools.r8.D8','--min-api','26','--lib',$jar,'--output',"$dir/dex","$dir/voice.jar")
Copy-Item "$dir/dex/classes.dex" "$dir/source/classes18.dex"
Copy-Item "$Work/vine-pulse-build/libvine_pulse.so" "$dir/source/lib/arm64-v8a/libvine_pulse.so" -Force
Invoke-VoiceBuild java @('-jar',$apktool,'b',"$dir/source",'-o',"$dir/unsigned.apk")
Invoke-VoiceBuild "$bt/zipalign.exe" @('-p','-f','4',"$dir/unsigned.apk","$dir/aligned.apk")
$keyDir=Join-Path $HOME '.android/wayondroid-voice'
$null=New-Item -ItemType Directory $keyDir -Force
$key="$keyDir/voice.p12"
$sealed="$keyDir/voice.dpapi"
if (!(Test-Path $sealed) -and !(Test-Path $key)) {
    $secret=[Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
    ConvertTo-SecureString $secret -AsPlainText -Force | ConvertFrom-SecureString | Set-Content $sealed
}
try {
    $env:WAYON_SIGN=[Net.NetworkCredential]::new('',(Get-Content $sealed | ConvertTo-SecureString)).Password
    if (!(Test-Path $key)) {
        Invoke-VoiceBuild keytool @('-genkeypair','-keystore',$key,'-storetype','PKCS12','-storepass:env','WAYON_SIGN','-alias','voice','-keyalg','RSA','-keysize','3072','-validity','10000','-dname','CN=Wayondroid Voice Local')
    }
    Invoke-VoiceBuild java @('-jar',"$bt/lib/apksigner.jar",'sign','--ks',$key,'--ks-pass','env:WAYON_SIGN','--out',"$Work/WayondroidVoice.apk","$dir/aligned.apk")
} finally {Remove-Item Env:WAYON_SIGN -ErrorAction SilentlyContinue}
Invoke-VoiceBuild java @('-jar',"$bt/lib/apksigner.jar",'verify','--verbose',"$Work/WayondroidVoice.apk")
