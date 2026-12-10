#Requires -Version 5.1
#Requires -RunAsAdministrator
<#
.SYNOPSIS
    Unregisters and uninstalls Nexime (千韵输入法) from Windows 10/11.
.PARAMETER InstallDir
    Installation directory (default: C:\Program Files\Nexime).
.PARAMETER RemoveUserData
    Also delete %LOCALAPPDATA%\Nexime and %APPDATA%\Nexime (user dictionary & settings).
#>
[CmdletBinding()]
param(
    [string]$InstallDir = "C:\Program Files\Nexime",
    [switch]$RemoveUserData
)

$ErrorActionPreference = "Continue"

$Clsid       = "{7F4A9E21-5C18-4D72-A8B3-9E1D4C6F2A01}"
$ProfileGuid = "{7F4A9E21-5C18-4D72-A8B3-9E1D4C6F2A02}"
$TipString   = "0804:$Clsid$ProfileGuid"
$RunKeyPath  = "HKCU:\Software\Microsoft\Windows\CurrentVersion\Run"
$RunValName  = "NeximeServer"

Write-Host "==> Uninstalling Nexime (千韵输入法)..." -ForegroundColor Cyan

# 1. Remove TIP from active keyboard layout list & WinUserLanguageList
try {
    if (-not ("Nexime.InputDll" -as [type])) {
        Add-Type -Namespace "Nexime" -Name "InputDll" -MemberDefinition @"
[DllImport("input.dll", CharSet = CharSet.Unicode, SetLastError = true)]
public static extern bool InstallLayoutOrTip(string psz, uint dwFlags);
"@
    }
    # ILOT_UNINSTALL = 0x00000001
    [void][Nexime.InputDll]::InstallLayoutOrTip($TipString, 1)
} catch {
    Write-Warning "InstallLayoutOrTip uninstall call failed: $_"
}

try {
    $langList = Get-WinUserLanguageList
    $modified = $false
    foreach ($lang in $langList) {
        if ($lang.InputMethodTips -contains $TipString) {
            [void]$lang.InputMethodTips.Remove($TipString)
            $modified = $true
        }
    }
    if ($modified) {
        Set-WinUserLanguageList -LanguageList $langList -Force
    }
} catch {
    Write-Warning "Could not update WinUserLanguageList: $_"
}

# 2. Remove auto-start entry
if (Test-Path $RunKeyPath) {
    Remove-ItemProperty -Path $RunKeyPath -Name $RunValName -ErrorAction SilentlyContinue
}

# 3. Stop running NeximeServer.exe
$installedServer = Join-Path $InstallDir "NeximeServer.exe"
if (Test-Path $installedServer) {
    try {
        & $installedServer --quit 2>$null | Out-Null
        Start-Sleep -Milliseconds 400
    } catch { }
}
Get-Process -Name "NeximeServer" -ErrorAction SilentlyContinue | ForEach-Object {
    Stop-Process -Id $_.Id -Force -ErrorAction SilentlyContinue
}

# 4. Unregister 32-bit and 64-bit TSF COM DLLs
$regsvr32 = Join-Path $env:SystemRoot "SysWOW64\regsvr32.exe"
$tsf32    = Join-Path $InstallDir "NeximeTSF32.dll"
if ((Test-Path $regsvr32) -and (Test-Path $tsf32)) {
    Write-Host "==> Unregistering 32-bit WOW64 TSF DLL..." -ForegroundColor Cyan
    Start-Process -FilePath $regsvr32 -ArgumentList @("/u", "/s", "`"$tsf32`"") -Wait | Out-Null
}

$regsvr64 = Join-Path $env:SystemRoot "System32\regsvr32.exe"
$tsf64    = Join-Path $InstallDir "NeximeTSF.dll"
if (Test-Path $tsf64) {
    Write-Host "==> Unregistering 64-bit TSF DLL..." -ForegroundColor Cyan
    Start-Process -FilePath $regsvr64 -ArgumentList @("/u", "/s", "`"$tsf64`"") -Wait | Out-Null
}

# 5. Remove installed files (schedule reboot cleanup if Explorer still holds a DLL mapping)
if (Test-Path $InstallDir) {
    try {
        Remove-Item -Path $InstallDir -Recurse -Force -ErrorAction Stop
    } catch {
        Write-Warning "Some files in '$InstallDir' are currently loaded by running apps; scheduling cleanup on next reboot."
        try {
            if (-not ("Nexime.Kernel32" -as [type])) {
                Add-Type -Namespace "Nexime" -Name "Kernel32" -MemberDefinition @"
[DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
public static extern bool MoveFileExW(string lpExistingFileName, string lpNewFileName, uint dwFlags);
"@
            }
            Get-ChildItem -Path $InstallDir -Recurse -File -ErrorAction SilentlyContinue | ForEach-Object {
                [void][Nexime.Kernel32]::MoveFileExW($_.FullName, $null, 4)
            }
            [void][Nexime.Kernel32]::MoveFileExW($InstallDir, $null, 4)
        } catch { }
    }
}

# 6. Optionally remove user data & configuration
if ($RemoveUserData) {
    $localData = Join-Path $env:LOCALAPPDATA "Nexime"
    $roamingCfg = Join-Path $env:APPDATA "Nexime"
    if (Test-Path $localData) {
        Remove-Item -Path $localData -Recurse -Force -ErrorAction SilentlyContinue
    }
    if (Test-Path $roamingCfg) {
        Remove-Item -Path $roamingCfg -Recurse -Force -ErrorAction SilentlyContinue
    }
    Write-Host "==> Removed user data and configuration." -ForegroundColor Yellow
} else {
    Write-Host "==> Preserved user dictionary and settings in %LOCALAPPDATA%\Nexime & %APPDATA%\Nexime." -ForegroundColor Gray
}

Write-Host "==> Nexime uninstallation complete." -ForegroundColor Green
