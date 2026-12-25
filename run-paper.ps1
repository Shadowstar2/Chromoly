<#
.SYNOPSIS
    Launches a local Paper 1.21+ test server with the JVM flags required by Chromoly FFM.

.PARAMETER ServerDir
    Directory containing the Paper server jar and plugins folder (default: .\run).

.PARAMETER PaperJar
    Name or path of the Paper server jar (default: paper-1.21.jar inside ServerDir).

.PARAMETER Memory
    Heap size passed to -Xms and -Xmx (default: 2G).

.PARAMETER NativeLibPath
    Optional explicit path to chromoly_core.dll passed via -Dchromoly.native.path.
#>
[CmdletBinding()]
param(
    [string]$ServerDir = ".\run",
    [string]$PaperJar = "paper-1.21.jar",
    [string]$Memory = "2G",
    [string]$NativeLibPath = ""
)

$ErrorActionPreference = "Stop"

if (-not (Test-Path $ServerDir)) {
    throw "Paper server directory '$ServerDir' does not exist. Create it and place your Paper 1.21+ jar there."
}

$jarPath = if ([System.IO.Path]::IsPathRooted($PaperJar)) {
    $PaperJar
} else {
    Join-Path $ServerDir $PaperJar
}

if (-not (Test-Path $jarPath)) {
    throw "Paper jar not found at '$jarPath'. Download Paper 1.21+ and pass -PaperJar <filename> if named differently."
}

$jvmArgs = @(
    "-Xms$Memory",
    "-Xmx$Memory",
    "--enable-native-access=ALL-UNNAMED"
)

# Detect Java major version so --enable-preview is added automatically on Java 21 (JEP 442).
$javaVersionLine = (& java -version 2>&1 | Select-Object -First 1) -as [string]
if ($javaVersionLine -match '"(\d+)') {
    $major = [int]$Matches[1]
    if ($major -eq 21) {
        $jvmArgs += "--enable-preview"
        Write-Host "Detected Java 21: enabling --enable-preview for Foreign Function & Memory API (JEP 442)."
    }
}

if (-not [string]::IsNullOrWhiteSpace($NativeLibPath)) {
    $resolvedNative = (Resolve-Path $NativeLibPath).Path
    $jvmArgs += "-Dchromoly.native.path=$resolvedNative"
}

$jvmArgs += @("-jar", (Resolve-Path $jarPath).Path, "--nogui")

Write-Host "Starting Paper with: java $($jvmArgs -join ' ')"
Push-Location $ServerDir
try {
    & java @jvmArgs
} finally {
    Pop-Location
}
