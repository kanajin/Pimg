#requires -Version 5.1
[CmdletBinding()]
param([switch]$PreflightOnly)

$ErrorActionPreference = 'Stop'
if ($env:OS -ne 'Windows_NT') { throw 'Run this script on Windows.' }

$problems = [System.Collections.Generic.List[string]]::new()
$drive = [System.IO.DriveInfo]::new([System.IO.Path]::GetPathRoot($PSScriptRoot))
if ($drive.AvailableFreeSpace -lt 12GB) {
    $problems.Add('At least 12 GiB free space is required before this desktop build.')
}
foreach ($tool in @('node', 'npm.cmd', 'cargo', 'rustc')) {
    if (-not (Get-Command $tool -ErrorAction SilentlyContinue)) {
        $problems.Add("Missing command: $tool")
    }
}
if (Get-Command node -ErrorAction SilentlyContinue) {
    $nodeVersion = & node --version
    if ($LASTEXITCODE -ne 0 -or $nodeVersion -notmatch '^v22\.') {
        $problems.Add("Expected Node 22; found: $nodeVersion")
    }
}
if (Get-Command rustc -ErrorAction SilentlyContinue) {
    $rustVersion = & rustc --version
    if ($LASTEXITCODE -ne 0 -or $rustVersion -notmatch '^rustc 1\.99\.1\s') {
        $problems.Add("Expected Rust 1.99.1; found: $rustVersion")
    }
    $rustHost = & rustc -vV
    if ($LASTEXITCODE -ne 0 -or -not ($rustHost -match '^host: x86_64-pc-windows-msvc$')) {
        $problems.Add('Expected the x86_64-pc-windows-msvc Rust toolchain.')
    }
}
$vswhere = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio\Installer\vswhere.exe'
if (Test-Path -LiteralPath $vswhere) {
    $visualStudio = & $vswhere -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
    if ($LASTEXITCODE -ne 0 -or -not $visualStudio) {
        $problems.Add('Missing Visual Studio C++ x64 build tools.')
    }
} else {
    $problems.Add('Visual Studio Installer/vswhere was not found; install C++ Build Tools.')
}
$sdk = Join-Path ${env:ProgramFiles(x86)} 'Windows Kits\10\Lib'
if (-not (Test-Path -LiteralPath $sdk)) { $problems.Add('Windows 10/11 SDK was not found.') }
# Microsoft's Evergreen registration is in the 32-bit machine view or current user.
# Read it explicitly so this check does not depend on PowerShell's bitness.
$webViewVersions = @()
foreach ($hive in @('LocalMachine', 'CurrentUser')) {
    $registry = $null
    $runtimeKey = $null
    try {
        $registry = [Microsoft.Win32.RegistryKey]::OpenBaseKey([Microsoft.Win32.RegistryHive]$hive, [Microsoft.Win32.RegistryView]::Registry32)
        $runtimeKey = $registry.OpenSubKey('Software\Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}')
        [version]$version = $null
        if ($runtimeKey -and [version]::TryParse([string]$runtimeKey.GetValue('pv'), [ref]$version) -and $version -gt [version]'0.0.0.0') {
            $webViewVersions += "$hive=$version"
        }
    } catch {
        Write-Output "WebView2 registration could not be read from ${hive}: $($_.Exception.Message)"
    } finally {
        if ($runtimeKey) { $runtimeKey.Dispose() }
        if ($registry) { $registry.Dispose() }
    }
}
if ($webViewVersions.Count) {
    Write-Output ("WebView2 Evergreen Runtime registered: " + ($webViewVersions -join ', '))
} else {
    Write-Output 'WebView2 Evergreen Runtime not detected. Packaging can proceed; the NSIS installer is configured to download it. Installation/runtime acceptance remains required.'
}
if ($problems.Count) {
    throw ("Build prerequisites need attention:`n - " + ($problems -join "`n - ") + "`nNo dependencies were installed or system settings changed.")
}
Write-Output 'Build prerequisites: Node 22, Rust 1.99.1 MSVC x64, C++ build tools and Windows SDK found. Runtime registration does not prove app startup.'
if ($PreflightOnly) { return }

function Invoke-Checked {
    param([string]$Program, [string[]]$Arguments)
    & $Program @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Program failed with exit code $LASTEXITCODE" }
}

$previousIncremental = $env:CARGO_INCREMENTAL
$env:CARGO_INCREMENTAL = '0'
Push-Location $PSScriptRoot
try {
    Invoke-Checked 'npm.cmd' @('ci')
    Invoke-Checked 'cargo' @('fmt', '--manifest-path', 'src-tauri/Cargo.toml', '--check')
    Invoke-Checked 'cargo' @('test', '--locked', '--manifest-path', 'src-tauri/Cargo.toml')
    Invoke-Checked 'cargo' @('clippy', '--locked', '--manifest-path', 'src-tauri/Cargo.toml', '--all-targets', '--', '-D', 'warnings')
    Invoke-Checked 'npm.cmd' @('run', 'build')
    $directory = Join-Path $PSScriptRoot 'src-tauri/target/x86_64-pc-windows-msvc/release/bundle/nsis'
    $installers = @(Get-ChildItem -LiteralPath $directory -Filter '*.exe' -File)
    if (-not $installers.Count) { throw 'No Windows installer was produced.' }
    $checksums = @($installers | Sort-Object Name | ForEach-Object {
        $hash = (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
        "$hash  $($_.Name)"
    })
    [System.IO.File]::WriteAllLines((Join-Path $directory 'SHA256SUMS.txt'), $checksums, [System.Text.UTF8Encoding]::new($false))
    Write-Output "BUILD PASSED: $directory"
    Write-Output 'Installer creation does not prove installation or WebView2 runtime acceptance.'
} finally {
    Pop-Location
    $env:CARGO_INCREMENTAL = $previousIncremental
}
