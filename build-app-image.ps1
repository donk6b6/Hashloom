[CmdletBinding()]
param(
    [string]$JdkHome = "",
    [string]$OutputDir = "target\app-image",
    [string]$AppVersion = "",
    [switch]$SkipMavenBuild,
    [switch]$RunTests,
    [switch]$Verify
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$projectRoot = Split-Path -Parent $MyInvocation.MyCommand.Definition
Push-Location $projectRoot

try {
    Write-Host "============================================================" -ForegroundColor Cyan
    Write-Host " Hashloom Stage 5-2 - Windows App-Image Builder (jpackage)" -ForegroundColor Cyan
    Write-Host "============================================================" -ForegroundColor Cyan

    # 1. Resolve JDK 21+ tools without modifying or overwriting any environment variables
    $resolvedJdkHome = $JdkHome
    if ([string]::IsNullOrWhiteSpace($resolvedJdkHome)) {
        $resolvedJdkHome = $env:JAVA_HOME
    }
    if ([string]::IsNullOrWhiteSpace($resolvedJdkHome)) {
        $javaCmd = Get-Command java -ErrorAction SilentlyContinue
        if ($null -eq $javaCmd) {
            throw "JDK 21+ was not found. Pass -JdkHome <path> or ensure java.exe is available."
        }
        $resolvedJdkHome = Split-Path -Parent (Split-Path -Parent $javaCmd.Source)
    }
    $resolvedJdkHome = [System.IO.Path]::GetFullPath($resolvedJdkHome)

    $javaExe = Join-Path $resolvedJdkHome "bin\java.exe"
    $jpackageExe = Join-Path $resolvedJdkHome "bin\jpackage.exe"
    $jlinkExe = Join-Path $resolvedJdkHome "bin\jlink.exe"

    foreach ($toolPath in @($javaExe, $jpackageExe, $jlinkExe)) {
        if (-not (Test-Path -LiteralPath $toolPath -PathType Leaf)) {
            throw "Required JDK tool missing: $toolPath (ensure full JDK 21+ is installed, not only a JRE)."
        }
    }

    $jpkgVerRaw = (& $jpackageExe --version 2>&1 | Out-String).Trim()
    if ($jpkgVerRaw -match '^(\d+)') {
        $majorVer = [int]$Matches[1]
        if ($majorVer -lt 21) {
            throw "JDK 21 or newer is required, found jpackage version: $jpkgVerRaw"
        }
    }
    Write-Host "[1/5] Using JDK ($jpkgVerRaw) at: $resolvedJdkHome" -ForegroundColor Green

    # 2. Read POM metadata & normalize Windows jpackage version (Windows requires major >= 1, numeric X.Y.Z)
    [xml]$pomXml = Get-Content -LiteralPath (Join-Path $projectRoot "pom.xml") -Encoding UTF8
    $artifactId = $pomXml.project.artifactId.Trim()
    $pomVersion = $pomXml.project.version.Trim()
    $mainClass = $pomXml.project.properties.'app.main.class'.Trim()
    $mainJarName = "$artifactId-$pomVersion.jar"

    $effectiveAppVersion = $AppVersion
    if ([string]::IsNullOrWhiteSpace($effectiveAppVersion)) {
        $numericPart = ($pomVersion -replace '-.*$', '').Trim()
        $segments = @($numericPart -split '\.' | Where-Object { $_ -match '^\d+$' } | ForEach-Object { [int]$_ })
        while ($segments.Count -lt 3) {
            $segments += 0
        }
        if ($segments[0] -lt 1) {
            # Windows PE/jpackage version specification forbids major version 0; map 0.x.y -> 1.0.x
            $effectiveAppVersion = "1.0.$($segments[1])"
        } else {
            $effectiveAppVersion = "$($segments[0]).$($segments[1]).$($segments[2])"
        }
    }
    Write-Host "      Artifact: $mainJarName | MainClass: $mainClass | AppVersion: $effectiveAppVersion"

    # 3. Execute Maven package phase via Maven Wrapper JAR (no JAVA_HOME mutation required)
    if (-not $SkipMavenBuild) {
        Write-Host "[2/5] Running Maven package to assemble JARs, DirectML native DLL, models, and icons..." -ForegroundColor Green
        $wrapperJar = Join-Path $projectRoot ".mvn\wrapper\maven-wrapper.jar"
        if (-not (Test-Path -LiteralPath $wrapperJar -PathType Leaf)) {
            throw "Maven wrapper JAR not found: $wrapperJar"
        }

        $mvnArgs = @(
            "-classpath", $wrapperJar,
            "-Dmaven.multiModuleProjectDirectory=$projectRoot",
            "org.apache.maven.wrapper.MavenWrapperMain",
            "package"
        )
        if (-not $RunTests) {
            $mvnArgs += "-DskipTests"
        }

        & $javaExe @mvnArgs
        if ($LASTEXITCODE -ne 0) {
            throw "Maven package failed with exit code $LASTEXITCODE"
        }
    } else {
        Write-Host "[2/5] Skipping Maven build (-SkipMavenBuild specified)." -ForegroundColor Yellow
    }

    # 4. Validate staged resources in target\jpackage-staging
    Write-Host "[3/5] Validating staged runtime dependencies, native libraries, models, and icons..." -ForegroundColor Green
    $stagingDir = Join-Path $projectRoot "target\jpackage-staging"
    $inputDir = Join-Path $stagingDir "input"
    $stagedModelsDir = Join-Path $stagingDir "models"
    $stagedIconsDir = Join-Path $stagingDir "icons"
    $stagedLicensesDir = Join-Path $stagingDir "licenses"

    $requiredFiles = @(
        (Join-Path $inputDir $mainJarName),
        (Join-Path $inputDir "native\win-x64\DirectML.dll"),
        (Join-Path $stagedModelsDir "tokenizer.json"),
        (Join-Path $stagedIconsDir "hashloom.ico"),
        (Join-Path $stagedIconsDir "hashloom.png"),
        (Join-Path $stagedLicensesDir "LICENSE.txt"),
        (Join-Path $stagedLicensesDir "THIRD-PARTY-LICENSES.txt")
    )
    foreach ($reqFile in $requiredFiles) {
        if (-not (Test-Path -LiteralPath $reqFile -PathType Leaf)) {
            throw "Required staged file is missing: $reqFile"
        }
    }

    $requiredJarPatterns = @(
        "javafx-base-*-win.jar",
        "javafx-controls-*-win.jar",
        "javafx-fxml-*-win.jar",
        "javafx-graphics-*-win.jar",
        "sqlite-jdbc-*.jar",
        "onnxruntime-directml-*.jar",
        "tokenizers-*.jar",
        "imageio-webp-*.jar",
        "gson-*.jar",
        "metadata-extractor-*.jar"
    )
    foreach ($pattern in $requiredJarPatterns) {
        $matched = @(Get-ChildItem -Path $inputDir -Filter $pattern -File -ErrorAction SilentlyContinue)
        if ($matched.Count -eq 0) {
            throw "Required runtime dependency matching '$pattern' is missing in $inputDir"
        }
    }

    $visionCandidates = @("vision_model.onnx", "vision_model_fp16.onnx", "vision_model_quantized.onnx", "siglip2_vision.onnx", "vision_encoder.onnx")
    $textCandidates = @("text_model.onnx", "text_model_fp16.onnx", "text_model_quantized.onnx", "siglip2_text.onnx", "text_encoder.onnx")

    $foundVision = $visionCandidates | Where-Object {
        (Test-Path -LiteralPath (Join-Path $stagedModelsDir $_) -PathType Leaf) -or
        (Test-Path -LiteralPath (Join-Path $stagedModelsDir "onnx\$_") -PathType Leaf)
    } | Select-Object -First 1

    $foundText = $textCandidates | Where-Object {
        (Test-Path -LiteralPath (Join-Path $stagedModelsDir $_) -PathType Leaf) -or
        (Test-Path -LiteralPath (Join-Path $stagedModelsDir "onnx\$_") -PathType Leaf)
    } | Select-Object -First 1

    if ($null -eq $foundVision) {
        throw "No SigLIP 2 Vision Encoder .onnx model found in $stagedModelsDir"
    }
    if ($null -eq $foundText) {
        throw "No SigLIP 2 Text Encoder .onnx model found in $stagedModelsDir"
    }
    Write-Host "      Models verified: Vision=$foundVision | Text=$foundText | Tokenizer=tokenizer.json"

    # 5. Build slim custom JRE + Windows App-Image via jpackage, then populate external models/ & icons/
    $destParent = if ([System.IO.Path]::IsPathRooted($OutputDir)) {
        $OutputDir
    } else {
        Join-Path $projectRoot $OutputDir
    }
    $destParent = [System.IO.Path]::GetFullPath($destParent)
    $appImageRoot = Join-Path $destParent "Hashloom"

    if (Test-Path -LiteralPath $appImageRoot) {
        Write-Host "      Cleaning previous app-image output at: $appImageRoot"
        Remove-Item -LiteralPath $appImageRoot -Recurse -Force
    }
    New-Item -ItemType Directory -Force -Path $destParent | Out-Null

    # Minimal required JDK 21 modules (verified via jdeps + JavaFX/Gson sun.misc.Unsafe + CJK charsets + TLS)
    $jdkModules = (@(
        "java.base",
        "java.compiler",
        "java.desktop",
        "java.logging",
        "java.management",
        "java.scripting",
        "java.sql",
        "java.xml",
        "jdk.charsets",
        "jdk.crypto.ec",
        "jdk.jfr",
        "jdk.unsupported"
    ) -join ",")

    $iconIcoPath = Join-Path $stagedIconsDir "hashloom.ico"

    Write-Host "[4/5] Building standalone Windows app-image with slim JRE via jpackage..." -ForegroundColor Green
    $jpackageArgs = @(
        "--type", "app-image",
        "--name", "Hashloom",
        "--app-version", $effectiveAppVersion,
        "--vendor", "Hashloom",
        "--description", "Hashloom",
        "--icon", $iconIcoPath,
        "--input", $inputDir,
        "--main-jar", $mainJarName,
        "--main-class", $mainClass,
        "--add-modules", $jdkModules,
        "--jlink-options", "--strip-debug --no-man-pages --no-header-files --compress=zip-6",
        "--java-options", "-Dfile.encoding=UTF-8",
        "--dest", $destParent
    )

    & $jpackageExe @jpackageArgs
    if ($LASTEXITCODE -ne 0) {
        throw "jpackage failed with exit code $LASTEXITCODE"
    }

    # Copy external read-only resources (models/, icons/, and license files) to <app-image>\Hashloom\
    $targetModelsDir = Join-Path $appImageRoot "models"
    $targetIconsDir = Join-Path $appImageRoot "icons"
    New-Item -ItemType Directory -Force -Path $targetModelsDir | Out-Null
    New-Item -ItemType Directory -Force -Path $targetIconsDir | Out-Null

    Copy-Item -Path (Join-Path $stagedModelsDir "*") -Destination $targetModelsDir -Recurse -Force
    Copy-Item -Path (Join-Path $stagedIconsDir "*") -Destination $targetIconsDir -Recurse -Force
    Copy-Item -LiteralPath (Join-Path $stagedLicensesDir "LICENSE.txt") -Destination (Join-Path $appImageRoot "LICENSE.txt") -Force
    Copy-Item -LiteralPath (Join-Path $stagedLicensesDir "THIRD-PARTY-LICENSES.txt") -Destination (Join-Path $appImageRoot "THIRD-PARTY-LICENSES.txt") -Force

    $launcherExe = Join-Path $appImageRoot "Hashloom.exe"
    if (-not (Test-Path -LiteralPath $launcherExe -PathType Leaf)) {
        throw "Expected launcher executable was not generated: $launcherExe"
    }

    # 6. Optional isolated Java-free verification (runs Hashloom.exe with stripped PATH & temp LOCALAPPDATA)
    if ($Verify) {
        Write-Host "[5/5] Running standalone Java-free verification on Hashloom.exe..." -ForegroundColor Green
        $verifyTempRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("hashloom-appimage-verify-" + [Guid]::NewGuid().ToString("N"))
        $isolatedLocalAppData = Join-Path $verifyTempRoot "LocalAppData"
        $reportFile = Join-Path $verifyTempRoot "verify-report.txt"
        New-Item -ItemType Directory -Force -Path $isolatedLocalAppData | Out-Null

        try {
            $psi = New-Object System.Diagnostics.ProcessStartInfo
            $psi.FileName = $launcherExe
            $psi.Arguments = "--verify-app-image=`"$reportFile`""
            # Deliberately use an unrelated working directory to simulate launching from anywhere
            $psi.WorkingDirectory = $verifyTempRoot
            $psi.UseShellExecute = $false
            $psi.RedirectStandardOutput = $true
            $psi.RedirectStandardError = $true

            # Simulate a clean Windows 10 environment with NO pre-installed Java on PATH or JAVA_HOME
            $winDir = $env:SystemRoot
            if ([string]::IsNullOrWhiteSpace($winDir)) { $winDir = "C:\Windows" }
            $psi.EnvironmentVariables["PATH"] = "$winDir\System32;$winDir;$winDir\System32\Wbem"
            if ($psi.EnvironmentVariables.ContainsKey("JAVA_HOME")) {
                $psi.EnvironmentVariables.Remove("JAVA_HOME")
            }
            if ($psi.EnvironmentVariables.ContainsKey("JDK_JAVA_OPTIONS")) {
                $psi.EnvironmentVariables.Remove("JDK_JAVA_OPTIONS")
            }
            if ($psi.EnvironmentVariables.ContainsKey("JAVA_TOOL_OPTIONS")) {
                $psi.EnvironmentVariables.Remove("JAVA_TOOL_OPTIONS")
            }
            $psi.EnvironmentVariables["LOCALAPPDATA"] = $isolatedLocalAppData

            $proc = [System.Diagnostics.Process]::Start($psi)
            $stdout = $proc.StandardOutput.ReadToEnd()
            $stderr = $proc.StandardError.ReadToEnd()
            if (-not $proc.WaitForExit(180000)) {
                $proc.Kill()
                throw "Hashloom.exe verification timed out after 180 seconds."
            }

            if (Test-Path -LiteralPath $reportFile -PathType Leaf) {
                Get-Content -LiteralPath $reportFile -Encoding UTF8 | ForEach-Object {
                    Write-Host "      [VERIFY] $_"
                }
            }
            if ($proc.ExitCode -ne 0) {
                throw "Hashloom.exe self-verification exited with code $($proc.ExitCode). Stderr: $stderr"
            }
            Write-Host "      Standalone Java-free startup & SigLIP 2 model inference PASSED!" -ForegroundColor Green
        } finally {
            if (Test-Path -LiteralPath $verifyTempRoot) {
                Remove-Item -LiteralPath $verifyTempRoot -Recurse -Force -ErrorAction SilentlyContinue
            }
        }
    } else {
        Write-Host "[5/5] Verification skipped (pass -Verify to run Java-free model smoke test)." -ForegroundColor DarkGray
    }

    $totalBytes = (Get-ChildItem -LiteralPath $appImageRoot -Recurse -File | Measure-Object -Property Length -Sum).Sum
    $runtimeBytes = (Get-ChildItem -LiteralPath (Join-Path $appImageRoot "runtime") -Recurse -File | Measure-Object -Property Length -Sum).Sum
    Write-Host "============================================================" -ForegroundColor Cyan
    Write-Host (" App-Image Ready : {0}" -f $appImageRoot) -ForegroundColor Green
    Write-Host (" Executable      : {0}" -f $launcherExe) -ForegroundColor Green
    Write-Host (" Slim JRE Size   : {0:N2} MB" -f ($runtimeBytes / 1MB)) -ForegroundColor Green
    Write-Host (" Total Size      : {0:N2} MB" -f ($totalBytes / 1MB)) -ForegroundColor Green
    Write-Host "============================================================" -ForegroundColor Cyan
} finally {
    Pop-Location
}
