<#
.SYNOPSIS
    Installs (or removes) a Windows Start Menu shortcut for Hoshi OCR.

.EXAMPLE
    .\install-start-menu.ps1
    .\install-start-menu.ps1 -ExtraArgs "--hotkey ctrl+f9"
    .\install-start-menu.ps1 -Startup
    .\install-start-menu.ps1 -Uninstall
#>
[CmdletBinding()]
param(
    [string]$ExtraArgs = "",
    [switch]$Startup,
    [switch]$Uninstall
)

$ErrorActionPreference = "Stop"

$shortcutName = "Hoshi OCR.lnk"
$startMenuDir = [Environment]::GetFolderPath("Programs")
$startupDir = [Environment]::GetFolderPath("Startup")
$startMenuLink = Join-Path $startMenuDir $shortcutName
$startupLink = Join-Path $startupDir $shortcutName

if ($Uninstall) {
    foreach ($link in @($startMenuLink, $startupLink)) {
        if (Test-Path $link) {
            Remove-Item -Force $link
            Write-Host "Removed $link"
        }
    }
    exit 0
}

$exe = Join-Path $PSScriptRoot "hoshi-ocr.exe"
if (-not (Test-Path $exe)) {
    throw "hoshi-ocr.exe not found at $exe. Build with 'make release-windows' first."
}

$icon = Join-Path $PSScriptRoot "hoshi-ocr.ico"
$arguments = "--pause-on-error"
if ($ExtraArgs.Trim()) {
    $arguments = "$arguments $($ExtraArgs.Trim())"
}

$shell = New-Object -ComObject WScript.Shell

function New-HoshiShortcut([string]$Path) {
    $sc = $shell.CreateShortcut($Path)
    $sc.TargetPath = $exe
    $sc.Arguments = $arguments
    $sc.WorkingDirectory = $PSScriptRoot
    $sc.Description = "Hoshi Reader Windows Fullscreen OCR Bridge"
    if (Test-Path $icon) {
        $sc.IconLocation = "$icon,0"
    }
    $sc.Save()
    Write-Host "Installed shortcut: $Path"
}

New-HoshiShortcut -Path $startMenuLink
if ($Startup) {
    New-HoshiShortcut -Path $startupLink
}
