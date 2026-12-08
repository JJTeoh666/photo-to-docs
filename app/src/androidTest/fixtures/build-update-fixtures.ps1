$ErrorActionPreference = 'Stop'
$project = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..\..\..\..')).Path
$taskFolder = Join-Path $project 'verification\update-fixture-build'
$assets = Join-Path $project 'app\src\androidTest\assets\updates'
New-Item -ItemType Directory -Force -Path $taskFolder,$assets | Out-Null
$sdk = Join-Path $env:LOCALAPPDATA 'Android\Sdk'
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
$tools = Join-Path $sdk 'build-tools\36.1.0'
$manifest = Join-Path $taskFolder 'AndroidManifest.xml'
@'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.jjteo.phototodocs" android:versionCode="14" android:versionName="1.7.1">
<uses-sdk android:minSdkVersion="26" android:targetSdkVersion="36"/><application android:label="Update test fixture"/>
</manifest>
'@ | Set-Content -LiteralPath $manifest -Encoding utf8
$unsigned = Join-Path $taskFolder 'unsigned.apk'
& (Join-Path $tools 'aapt2.exe') link -I (Join-Path $sdk 'platforms\android-36\android.jar') --manifest $manifest -o $unsigned
if ($LASTEXITCODE -ne 0) { throw 'Fixture packaging failed.' }
$foreign = Join-Path $taskFolder 'foreign.jks'
if (-not (Test-Path -LiteralPath $foreign)) {
    & (Join-Path $env:JAVA_HOME 'bin\keytool.exe') -genkeypair -keystore $foreign -storepass fixturepass -keypass fixturepass -alias fixture -dname 'CN=Foreign test fixture' -keyalg RSA -keysize 2048 -validity 3650 -noprompt
    if ($LASTEXITCODE -ne 0) { throw 'Fixture signing key creation failed.' }
}
& (Join-Path $tools 'apksigner.bat') sign --ks (Join-Path $project '.android\debug.keystore') --ks-pass pass:android --key-pass pass:android --out (Join-Path $assets 'newer.apk') $unsigned
if ($LASTEXITCODE -ne 0) { throw 'Run a debug app build first to create its signing key.' }
& (Join-Path $tools 'apksigner.bat') sign --ks $foreign --ks-pass pass:fixturepass --key-pass pass:fixturepass --out (Join-Path $assets 'foreign.apk') $unsigned
if ($LASTEXITCODE -ne 0) { throw 'Foreign fixture signing failed.' }
Write-Output 'Generated tiny test-only APKs. Device tests intercept installation; these fixtures must never be installed.'
