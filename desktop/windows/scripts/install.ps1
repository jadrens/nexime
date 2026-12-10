#Requires -Version 5.1
#Requires -RunAsAdministrator
<#
.SYNOPSIS
    Installs and registers Nexime (千韵输入法) for Windows 10/11 (TSF + NeximeServer).
.PARAMETER InstallDir
    Target installation directory (default: C:\Program Files\Nexime).
.PARAMETER DataSourceDir
    Optional directory containing dictionary/model assets (defaults to .\data beside this script).
.PARAMETER SkipLaunch
    Do not launch NeximeServer.exe after installation.
#>
[CmdletBinding()]
param(
    [string]$InstallDir = "C:\Program Files\Nexime",
    [string]$DataSourceDir = "",
    [switch]$SkipLaunch
)

$ErrorActionPreference = "Stop"

$Clsid       = "{7F4A9E21-5C18-4D72-A8B3-9E1D4C6F2A01}"
$ProfileGuid = "{7F4A9E21-5C18-4D72-A8B3-9E1D4C6F2A02}"
$TipString   = "0804:$Clsid$ProfileGuid"
$RunKeyPath  = "HKCU:\Software\Microsoft\Windows\CurrentVersion\Run"
$RunValName  = "NeximeServer"
$SourceDir   = $PSScriptRoot

Write-Host "==> Installing Nexime (千韵输入法) to '$InstallDir'..." -ForegroundColor Cyan

# 1. Stop any running NeximeServer instance gracefully before overwriting binaries
$existingServer = Join-Path $InstallDir "NeximeServer.exe"
if (Test-Path $existingServer) {
    try {
        & $existingServer --quit 2>$null | Out-Null
        Start-Sleep -Milliseconds 400
    } catch { }
}
Get-Process -Name "NeximeServer" -ErrorAction SilentlyContinue | ForEach-Object {
    try {
        Stop-Process -Id $_.Id -Force -ErrorAction SilentlyContinue
    } catch { }
}

# 2. Copy binaries and scripts into Program Files\Nexime
New-Item -ItemType Directory -Path $InstallDir -Force | Out-Null

$requiredFiles = @("NeximeServer.exe", "NeximeTSF.dll")
foreach ($file in $requiredFiles) {
    $src = Join-Path $SourceDir $file
    if (-not (Test-Path $src)) {
        throw "Missing required file: $src"
    }
    Copy-Item -Path $src -Destination (Join-Path $InstallDir $file) -Force
}

$optionalFiles = @("NeximeTSF32.dll", "install.ps1", "uninstall.ps1")
foreach ($file in $optionalFiles) {
    $src = Join-Path $SourceDir $file
    if (Test-Path $src) {
        Copy-Item -Path $src -Destination (Join-Path $InstallDir $file) -Force
    }
}

# 3. Copy dictionary & optional model assets into %LOCALAPPDATA%\Nexime
$LocalDataDir = Join-Path $env:LOCALAPPDATA "Nexime"
New-Item -ItemType Directory -Path $LocalDataDir -Force | Out-Null

if ([string]::IsNullOrWhiteSpace($DataSourceDir)) {
    $candidateDataDir = Join-Path $SourceDir "data"
    if (Test-Path $candidateDataDir) {
        $DataSourceDir = $candidateDataDir
    }
}

if (-not [string]::IsNullOrWhiteSpace($DataSourceDir) -and (Test-Path $DataSourceDir)) {
    Write-Host "==> Copying dictionary assets to '$LocalDataDir'..." -ForegroundColor Cyan
    $assetNames = @(
        "rime_base_words.sqlite",
        "pinyin_lexicon.sqlite",
        "single_chars.json",
        "custom_phrases.json",
        "typo_graph.json"
    )
    foreach ($asset in $assetNames) {
        $srcAsset = Join-Path $DataSourceDir $asset
        if (Test-Path $srcAsset) {
            Copy-Item -Path $srcAsset -Destination (Join-Path $LocalDataDir $asset) -Force
        }
    }
    Get-ChildItem -Path $DataSourceDir -Filter "*.gguf" -ErrorAction SilentlyContinue | ForEach-Object {
        $modelsDir = Join-Path $LocalDataDir "models"
        New-Item -ItemType Directory -Path $modelsDir -Force | Out-Null
        Copy-Item -Path $_.FullName -Destination (Join-Path $modelsDir $_.Name) -Force
    }
}

# 4. Register 64-bit and 32-bit (WOW64) TSF COM DLLs via regsvr32
$regsvr64 = Join-Path $env:SystemRoot "System32\regsvr32.exe"
$tsf64    = Join-Path $InstallDir "NeximeTSF.dll"
Write-Host "==> Registering 64-bit TSF DLL: $tsf64" -ForegroundColor Cyan
$proc64 = Start-Process -FilePath $regsvr64 -ArgumentList @("/s", "`"$tsf64`"") -Wait -PassThru
if ($proc64.ExitCode -ne 0) {
    throw "regsvr32 failed for NeximeTSF.dll with exit code $($proc64.ExitCode)"
}

$regsvr32 = Join-Path $env:SystemRoot "SysWOW64\regsvr32.exe"
$tsf32    = Join-Path $InstallDir "NeximeTSF32.dll"
if ((Test-Path $regsvr32) -and (Test-Path $tsf32)) {
    Write-Host "==> Registering 32-bit WOW64 TSF DLL: $tsf32" -ForegroundColor Cyan
    $proc32 = Start-Process -FilePath $regsvr32 -ArgumentList @("/s", "`"$tsf32`"") -Wait -PassThru
    if ($proc32.ExitCode -ne 0) {
        Write-Warning "regsvr32 returned exit code $($proc32.ExitCode) for NeximeTSF32.dll"
    }
}

# 5. Add TIP profile to WinUserLanguageList (zh-CN) & activate via input.dll InstallLayoutOrTip
Write-Host "==> Enabling TSF input profile ($TipString)..." -ForegroundColor Cyan
try {
    $langList = Get-WinUserLanguageList
    $zhLang = $langList | Where-Object {
        $_.LanguageTag -eq "zh-Hans-CN" -or $_.LanguageTag -eq "zh-CN"
    } | Select-Object -First 1

    if (-not $zhLang) {
        $zhLang = New-WinUserLanguageList -Language "zh-Hans-CN"
        $langList.Add($zhLang[0])
        $zhLang = $langList | Where-Object {
            $_.LanguageTag -eq "zh-Hans-CN" -or $_.LanguageTag -eq "zh-CN"
        } | Select-Object -First 1
    }

    if ($zhLang -and ($zhLang.InputMethodTips -notcontains $TipString)) {
        $zhLang.InputMethodTips.Add($TipString)
        Set-WinUserLanguageList -LanguageList $langList -Force
    }
} catch {
    Write-Warning "Could not update WinUserLanguageList automatically: $_"
}

try {
    if (-not ("Nexime.InputDll" -as [type])) {
        Add-Type -Namespace "Nexime" -Name "InputDll" -MemberDefinition @"
[DllImport("input.dll", CharSet = CharSet.Unicode, SetLastError = true)]
public static extern bool InstallLayoutOrTip(string psz, uint dwFlags);
"@
    }
    [void][Nexime.InputDll]::InstallLayoutOrTip($TipString, 0)
} catch {
    Write-Warning "InstallLayoutOrTip call failed (you may add Nexime via Windows Language Settings): $_"
}

# 6. Register NeximeServer.exe for user sign-in autostart
Write-Host "==> Configuring auto-start registry entry..." -ForegroundColor Cyan
if (-not (Test-Path $RunKeyPath)) {
    New-Item -Path $RunKeyPath -Force | Out-Null
}
$installedServer = Join-Path $InstallDir "NeximeServer.exe"
Set-ItemProperty -Path $RunKeyPath -Name $RunValName -Value "`"$installedServer`""

# 7. Launch NeximeServer.exe
if (-not $SkipLaunch) {
    Write-Host "==> Starting NeximeServer.exe..." -ForegroundColor Cyan
    Start-Process -FilePath $installedServer -WorkingDirectory $InstallDir
}

Write-Host "==> Nexime installation complete! Press Win+Space to switch to 千韵输入法 (Nexime)." -ForegroundColor Green
