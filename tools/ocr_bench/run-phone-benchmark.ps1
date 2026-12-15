<#
Runs the offline-OCR benchmark (plan.md, Phase 0) on a connected phone and scores it on this laptop.

  1. Builds and installs the debug app and its test APK (same debug key, so notes and downloaded models are kept).
  2. Copies the photos from benchmark\pages to the app's benchmark folder on the phone.
  3. Runs OcrBenchmarkTest with the models already installed in the app.
  4. Copies the results back to benchmark\results\<run> and writes report.md there.

Ground truth: benchmark\pages\<page>.md (see tools\ocr_bench\README.md). Photos and results stay out of git.
#>
param(
    [string]$Pages = '',
    [string]$Results = '',
    [string]$Variants = 'app,v3',
    [string]$Serial = '',
    # Extra instrumentation arguments for experiments, e.g. 'ocrXnnpack=true','ocrSessionBudgetMb=0' (see OcrBenchmarkTest).
    [string[]]$Extra = @(),
    # Gradle properties for the build, e.g. 'ortVersion=1.32.0'.
    [string[]]$BuildProperties = @(),
    # Folder with ppfn-encoder.onnx, ppfn-step.onnx and ppfn-tokens.json (tools\ocr_bench\formula_export): copied into
    # the app's private formula-net folder, where the app uses them instead of pix2text-mfr. Never published.
    [string]$FormulaNet = '',
    # Removes the sideloaded formula-net files from the phone after the run.
    [switch]$RemoveFormulaNet,
    # Folder with p2t-cross.onnx, p2t-step.onnx, p2t-manifest.json and optionally p2t-encoder.onnx (formula_export\p2t_pack.py):
    # pix2text-mfr's KV-cache decoder, copied into the app's private formula-kv folder. Never published.
    [string]$Pix2TextKv = '',
    # Removes the sideloaded formula-kv files from the phone after the run.
    [switch]$RemovePix2TextKv,
    [switch]$SkipInstall
)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
if (-not $Pages) { $Pages = Join-Path $root 'benchmark\pages' }
if (-not $Results) { $Results = Join-Path $root 'benchmark\results' }
if (-not (Test-Path -LiteralPath $Pages)) { throw "Put benchmark photos and their .md ground truth in $Pages first." }
$photos = @(Get-ChildItem -LiteralPath $Pages -File | Where-Object { $_.Extension -match '^\.(jpe?g|png|webp)$' })
if ($photos.Count -eq 0) { throw "No .jpg, .png or .webp photos in $Pages." }

$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
$adb = Join-Path $sdk 'platform-tools\adb.exe'
if (-not (Test-Path -LiteralPath $adb)) { throw "adb not found at $adb. Install Android SDK platform-tools in Android Studio." }

# adb prints progress on stderr; Windows PowerShell 5.1 would turn that into errors, so collect it as text instead.
function Invoke-Adb {
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try { & $adb @args 2>&1 | ForEach-Object { "$_" } }
    finally { $ErrorActionPreference = $previous }
}

$attached = @(Invoke-Adb devices | Select-String -Pattern '^(\S+)\s+device$' | ForEach-Object { $_.Matches[0].Groups[1].Value })
if ($attached.Count -eq 0) { throw 'No device found. Connect the phone with USB debugging on and accept the prompt on the phone.' }
if (-not $Serial) {
    if ($attached.Count -gt 1) { throw "More than one device is connected ($($attached -join ', ')). Pass -Serial <id>." }
    $Serial = $attached[0]
}
$env:ANDROID_SERIAL = $Serial
# Build for the device's own CPU. The default build is arm64-only; on the x86_64 Android Studio emulator those native
# libraries run through ARM translation, which makes OCR about 2.5x slower and can crash the app (heap corruption).
$abi = ((Invoke-Adb -s $Serial shell getprop ro.product.cpu.abi) -join '').Trim()
Write-Host "Device: $Serial ($abi)"

if (-not $SkipInstall) {
    $tasks = @('installDebug', 'installDebugAndroidTest')
    if ($abi -in @('arm64-v8a', 'x86_64')) { $tasks += "-PpreviewAbi=$abi" }
    foreach ($property in $BuildProperties) { $tasks += "-P$property" }
    & (Join-Path $root 'build.ps1') -Tasks $tasks
    if ($LASTEXITCODE -ne 0) { throw 'Build or install failed.' }
}
$installedAbi = ((Invoke-Adb -s $Serial shell dumpsys package com.jjteo.phototodocs | Select-String 'primaryCpuAbi=(\S+)' | ForEach-Object { $_.Matches[0].Groups[1].Value }) | Select-Object -First 1)
if ($installedAbi -and $installedAbi -ne $abi) {
    Write-Warning "The installed app uses $installedAbi native code on a $abi device (ARM translation). Timings are not representative and the app may crash; run without -SkipInstall to build for $abi."
}

$package = 'com.jjteo.phototodocs'
$remote = "/sdcard/Android/data/$package/files/ocr-benchmark"   # results, written by the app
# Photos go to the app's private storage through run-as (debug builds only). Some phones (MagicOS) do not let the
# app read files that adb itself wrote into Android/data, so that folder is used only for the app's own results.
$staging = '/data/local/tmp/photo-to-docs-benchmark'
$pagesOnDevice = "/data/user/0/$package/files/ocr-benchmark-pages"
Invoke-Adb -s $Serial shell rm -rf $staging | Out-Null
Invoke-Adb -s $Serial shell mkdir -p $staging | Out-Null
Invoke-Adb -s $Serial shell run-as $package rm -rf files/ocr-benchmark-pages | Out-Null
Invoke-Adb -s $Serial shell run-as $package mkdir -p files/ocr-benchmark-pages | Out-Null
foreach ($photo in $photos) {
    $pushed = Invoke-Adb -s $Serial push $photo.FullName "$staging/$($photo.Name)"
    if ($LASTEXITCODE -ne 0) { throw "Could not copy $($photo.Name) to the phone: $pushed" }
    Invoke-Adb -s $Serial shell chmod 644 "$staging/$($photo.Name)" | Out-Null
    $copied = Invoke-Adb -s $Serial shell run-as $package cp "$staging/$($photo.Name)" "files/ocr-benchmark-pages/$($photo.Name)"
    if ($LASTEXITCODE -ne 0) { throw "Could not hand $($photo.Name) to the app (is the debug build installed?): $copied" }
}
# Copies a sideload pack into the app's private folder, skipping files whose SHA-256 already matches. Files in that
# folder which the pack does not list are deleted.
function Push-Pack([string]$Dir, [string]$Folder, [string[]]$Names) {
    Invoke-Adb -s $Serial shell run-as $package mkdir -p "files/$Folder" | Out-Null
    $present = @(Invoke-Adb -s $Serial shell run-as $package ls "files/$Folder" | ForEach-Object { "$_".Trim() } | Where-Object { $_ })
    foreach ($name in $present) {
        if ($name -notin $Names) { Invoke-Adb -s $Serial shell run-as $package rm -f "files/$Folder/$name" | Out-Null }
    }
    foreach ($name in $Names) {
        $local = Join-Path $Dir $name
        if (-not (Test-Path -LiteralPath $local)) { throw "Missing $local." }
        $size = (Get-Item -LiteralPath $local).Length
        $hash = (Get-FileHash -LiteralPath $local -Algorithm SHA256).Hash.ToLowerInvariant()
        $onPhone = ((Invoke-Adb -s $Serial shell run-as $package sha256sum "files/$Folder/$name") -join '').Trim()
        if ($onPhone.StartsWith($hash)) { continue }
        $pushed = Invoke-Adb -s $Serial push $local "$staging/$name"
        if ($LASTEXITCODE -ne 0) { throw "Could not copy $name to the phone: $pushed" }
        Invoke-Adb -s $Serial shell chmod 644 "$staging/$name" | Out-Null
        $copied = Invoke-Adb -s $Serial shell run-as $package cp "$staging/$name" "files/$Folder/$name"
        if ($LASTEXITCODE -ne 0) { throw "Could not hand $name to the app: $copied" }
        Write-Host "Sideloaded $name ($([math]::Round($size / 1MB, 1)) MB)."
    }
}
if ($FormulaNet) { Push-Pack $FormulaNet 'formula-net' @('ppfn-encoder.onnx', 'ppfn-step.onnx', 'ppfn-tokens.json', 'ppfn-manifest.json') }
if ($Pix2TextKv) {
    $names = @('p2t-cross.onnx', 'p2t-step.onnx', 'p2t-manifest.json')
    if (Test-Path -LiteralPath (Join-Path $Pix2TextKv 'p2t-encoder.onnx')) { $names += 'p2t-encoder.onnx' }
    Push-Pack $Pix2TextKv 'formula-kv' $names
}
Invoke-Adb -s $Serial shell rm -rf $staging | Out-Null
Write-Host "Copied $($photos.Count) photos. Running the benchmark (this can take several minutes)..."
# Wake the screen (like pressing the power button) so a phone on battery is not dozing when the run starts; the test
# then keeps it on with a blank page (BenchmarkAwakeActivity, debug builds) for the rest of the run.
Invoke-Adb -s $Serial shell input keyevent KEYCODE_WAKEUP | Out-Null

$extraArgs = @()
foreach ($pair in $Extra) {
    $key, $value = $pair -split '=', 2
    if (-not $value) { throw "Use key=value for -Extra ($pair)." }
    $extraArgs += @('-e', $key, $value)
}
$output = Invoke-Adb -s $Serial shell am instrument -w -e ocrBenchmark true -e ocrBenchmarkVariants $Variants `
    -e ocrBenchmarkPages $pagesOnDevice @extraArgs `
    -e class com.jjteo.phototodocs.ai.OcrBenchmarkTest com.jjteo.phototodocs.test/androidx.test.runner.AndroidJUnitRunner
Invoke-Adb -s $Serial shell run-as $package rm -rf files/ocr-benchmark-pages | Out-Null
if ($RemoveFormulaNet) { Invoke-Adb -s $Serial shell run-as $package rm -rf files/formula-net | Out-Null }
if ($RemovePix2TextKv) { Invoke-Adb -s $Serial shell run-as $package rm -rf files/formula-kv | Out-Null }
$output | Write-Host
if (($output -join "`n") -notmatch 'OK \(1 test\)') { throw 'The benchmark test did not pass. See the output above and logcat tag PhotoToDocsBench.' }

New-Item -ItemType Directory -Force -Path $Results | Out-Null
$runs = @(Invoke-Adb -s $Serial shell ls "$remote/results" | ForEach-Object { $_.Trim() } | Where-Object { $_ -match '^\d{8}-\d{6}$' } | Sort-Object)
if ($runs.Count -eq 0) { throw 'No results were written on the phone.' }
$run = $runs[-1]
$pulled = Invoke-Adb -s $Serial pull "$remote/results/$run" $Results
if ($LASTEXITCODE -ne 0) { throw "Could not copy the results from the phone: $pulled" }
$runDir = Join-Path $Results $run

& python -I (Join-Path $PSScriptRoot 'score.py') --truth $Pages --results $runDir --report (Join-Path $runDir 'report.md') --json (Join-Path $runDir 'summary.json')
if ($LASTEXITCODE -ne 0) { throw 'Scoring failed.' }
Write-Host "Done: $runDir\report.md"
