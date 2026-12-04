[CmdletBinding()]
param(
    [string]$AppImageDir = "target\app-image\Hashloom",
    [string]$OutputDir = "target\installer",
    [string]$AppVersion = "",
    [string]$IsccPath = "",
    [switch]$RebuildAppImage,
    [switch]$DryRun
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$projectRoot = Split-Path -Parent $MyInvocation.MyCommand.Definition
Push-Location $projectRoot

function Resolve-IsccExecutable {
    param([string]$ExplicitPath)

    if (-not [string]::IsNullOrWhiteSpace($ExplicitPath)) {
        $fullExplicit = [System.IO.Path]::GetFullPath($ExplicitPath)
        if (-not (Test-Path -LiteralPath $fullExplicit -PathType Leaf)) {
            throw "Specified ISCC.exe was not found: $fullExplicit"
        }
        return $fullExplicit
    }

    $cmd = Get-Command ISCC.exe -ErrorAction SilentlyContinue
    if ($null -ne $cmd) {
        return $cmd.Source
    }

    $candidatePaths = @(
        "${env:ProgramFiles(x86)}\Inno Setup 6\ISCC.exe",
        "$env:ProgramFiles\Inno Setup 6\ISCC.exe",
        "$env:LOCALAPPDATA\Programs\Inno Setup 6\ISCC.exe",
        "${env:ProgramFiles(x86)}\Inno Setup 5\ISCC.exe",
        "$env:ProgramFiles\Inno Setup 5\ISCC.exe"
    )
    foreach ($candidate in $candidatePaths) {
        if (-not [string]::IsNullOrWhiteSpace($candidate) -and (Test-Path -LiteralPath $candidate -PathType Leaf)) {
            return $candidate
        }
    }

    $regRoots = @(
        "HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\*",
        "HKLM:\SOFTWARE\WOW6432Node\Microsoft\Windows\CurrentVersion\Uninstall\*",
        "HKCU:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\*"
    )
    foreach ($root in $regRoots) {
        $entries = Get-ItemProperty -Path $root -ErrorAction SilentlyContinue |
            Where-Object { ($_.PSObject.Properties['DisplayName'] -and $_.DisplayName -like "*Inno Setup*") -and ($_.PSObject.Properties['InstallLocation'] -and -not [string]::IsNullOrWhiteSpace($_.InstallLocation)) }
        foreach ($entry in $entries) {
            $regIscc = Join-Path $entry.InstallLocation "ISCC.exe"
            if (Test-Path -LiteralPath $regIscc -PathType Leaf) {
                return $regIscc
            }
        }
    }

    return $null
}

try {
    Write-Host "============================================================" -ForegroundColor Cyan
    Write-Host " Hashloom Stage 5-3 - Single Installer Builder (Inno Setup)" -ForegroundColor Cyan
    Write-Host "============================================================" -ForegroundColor Cyan

    # 1. Resolve version from pom.xml using the same normalization rule as Stage 5-2
    $effectiveAppVersion = $AppVersion
    if ([string]::IsNullOrWhiteSpace($effectiveAppVersion)) {
        [xml]$pomXml = Get-Content -LiteralPath (Join-Path $projectRoot "pom.xml") -Encoding UTF8
        $pomVersion = $pomXml.project.version.Trim()
        $numericPart = ($pomVersion -replace '-.*$', '').Trim()
        $segments = @($numericPart -split '\.' | Where-Object { $_ -match '^\d+$' } | ForEach-Object { [int]$_ })
        while ($segments.Count -lt 3) {
            $segments += 0
        }
        if ($segments[0] -lt 1) {
            $effectiveAppVersion = "1.0.$($segments[1])"
        } else {
            $effectiveAppVersion = "$($segments[0]).$($segments[1]).$($segments[2])"
        }
    }
    Write-Host "[1/4] Target AppVersion: $effectiveAppVersion" -ForegroundColor Green

    # 2. Resolve paths & optionally rebuild Stage 5-2 app-image
    $resolvedAppImageDir = if ([System.IO.Path]::IsPathRooted($AppImageDir)) {
        [System.IO.Path]::GetFullPath($AppImageDir)
    } else {
        [System.IO.Path]::GetFullPath((Join-Path $projectRoot $AppImageDir))
    }

    $resolvedOutputDir = if ([System.IO.Path]::IsPathRooted($OutputDir)) {
        [System.IO.Path]::GetFullPath($OutputDir)
    } else {
        [System.IO.Path]::GetFullPath((Join-Path $projectRoot $OutputDir))
    }

    $issPath = Join-Path $projectRoot "hashloom.iss"
    if (-not (Test-Path -LiteralPath $issPath -PathType Leaf)) {
        throw "Inno Setup script not found: $issPath"
    }

    $launcherExe = Join-Path $resolvedAppImageDir "Hashloom.exe"
    if ($RebuildAppImage -or (-not (Test-Path -LiteralPath $launcherExe -PathType Leaf))) {
        $appImageScript = Join-Path $projectRoot "build-app-image.ps1"
        if (-not (Test-Path -LiteralPath $appImageScript -PathType Leaf)) {
            throw "App-image is missing ($launcherExe) and build-app-image.ps1 was not found."
        }
        Write-Host "[2/4] Building Stage 5-2 app-image via build-app-image.ps1..." -ForegroundColor Green
        & $appImageScript -AppVersion $effectiveAppVersion
    } else {
        Write-Host "[2/4] Using existing Stage 5-2 app-image: $resolvedAppImageDir" -ForegroundColor Green
    }

    # 3. Validate required app-image files before invoking Inno Setup compiler
    Write-Host "[3/4] Validating Stage 5-2 app-image structure and icon assets..." -ForegroundColor Green
    $requiredRelativePaths = @(
        "Hashloom.exe",
        "app\Hashloom.cfg",
        "app\native\win-x64\DirectML.dll",
        "runtime\bin\server\jvm.dll",
        "models\tokenizer.json",
        "icons\hashloom.ico",
        "icons\hashloom.png"
    )
    foreach ($relPath in $requiredRelativePaths) {
        $fullPath = Join-Path $resolvedAppImageDir $relPath
        if (-not (Test-Path -LiteralPath $fullPath -PathType Leaf)) {
            throw "Required app-image file missing: $fullPath (re-run .\build-app-image.ps1 first)."
        }
    }

    foreach ($licenseFile in @("LICENSE.txt", "THIRD-PARTY-LICENSES.txt")) {
        $licensePath = Join-Path $projectRoot $licenseFile
        if (-not (Test-Path -LiteralPath $licensePath -PathType Leaf)) {
            throw "Required license file missing in project root: $licensePath"
        }
    }

    $onnxModels = @(Get-ChildItem -LiteralPath (Join-Path $resolvedAppImageDir "models") -Filter "*.onnx" -Recurse -File -ErrorAction SilentlyContinue)
    if ($onnxModels.Count -lt 2) {
        throw "Expected at least 2 SigLIP 2 .onnx model files (vision + text) under $(Join-Path $resolvedAppImageDir 'models'), found $($onnxModels.Count)."
    }

    $appImageBytes = (Get-ChildItem -LiteralPath $resolvedAppImageDir -Recurse -File | Measure-Object -Property Length -Sum).Sum
    Write-Host ("      Verified app-image payload: {0:N2} MB ({1} ONNX models)" -f ($appImageBytes / 1MB), $onnxModels.Count)

    # 4. Locate ISCC.exe and compile single setup.exe
    $resolvedIscc = Resolve-IsccExecutable -ExplicitPath $IsccPath
    $isccArgs = @(
        "/DAppVersion=$effectiveAppVersion",
        "/DAppImageDir=$resolvedAppImageDir",
        "/DOutputDir=$resolvedOutputDir",
        $issPath
    )

    if ($DryRun) {
        $displayIscc = if ($null -ne $resolvedIscc) { $resolvedIscc } else { "<ISCC.exe (not installed locally)>" }
        Write-Host "[4/4] DryRun mode - skipping ISCC compilation." -ForegroundColor Yellow
        Write-Host ("      Command: `"{0}`" {1}" -f $displayIscc, (($isccArgs | ForEach-Object { "`"$_`"" }) -join " "))
        return
    }

    if ($null -eq $resolvedIscc) {
        throw @(
            "Inno Setup Compiler (ISCC.exe) was not found on this machine.",
            "Install Inno Setup 6 (e.g. `winget install JRSoftware.InnoSetup` or from https://jrsoftware.org/isdl.php),",
            "then re-run .\build-installer.ps1 (or pass -IsccPath <path-to-ISCC.exe>)."
        ) -join [Environment]::NewLine
    }

    New-Item -ItemType Directory -Force -Path $resolvedOutputDir | Out-Null
    Write-Host "[4/4] Compiling single setup.exe with Inno Setup: $resolvedIscc" -ForegroundColor Green
    & $resolvedIscc @isccArgs
    if ($LASTEXITCODE -ne 0) {
        throw "ISCC.exe failed with exit code $LASTEXITCODE"
    }

    $setupExePath = Join-Path $resolvedOutputDir "setup.exe"
    if (-not (Test-Path -LiteralPath $setupExePath -PathType Leaf)) {
        throw "Expected installer executable was not generated: $setupExePath"
    }

    $setupBytes = (Get-Item -LiteralPath $setupExePath).Length
    Write-Host "============================================================" -ForegroundColor Cyan
    Write-Host (" Installer Ready : {0}" -f $setupExePath) -ForegroundColor Green
    Write-Host (" Installer Size  : {0:N2} MB" -f ($setupBytes / 1MB)) -ForegroundColor Green
    Write-Host "============================================================" -ForegroundColor Cyan
} finally {
    Pop-Location
}
