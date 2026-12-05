# ===========================================================================
#  织站 / Loom v2 —— 一键构建
#
#  用法：  pwsh -File scripts\build.ps1
#          pwsh -File scripts\build.ps1 -SkipTests
#
#  做两件事：
#    1. Maven 多模块打包 → loom-boot/target/loom.jar
#    2. 前端打包         → frontend/dist/（交给 Nginx 托管，不打进 jar）
# ===========================================================================
param(
    [switch]$SkipTests
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

function Resolve-Jdk {
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) {
        return $env:JAVA_HOME
    }
    foreach ($candidate in @("D:\develop\language\jdk21", "C:\Program Files\Java\jdk-21")) {
        if (Test-Path (Join-Path $candidate "bin\java.exe")) { return $candidate }
    }
    throw "找不到 JDK 21。请设置 JAVA_HOME。"
}

function Resolve-Maven {
    if ($env:MAVEN_HOME -and (Test-Path (Join-Path $env:MAVEN_HOME "bin\mvn.cmd"))) {
        return Join-Path $env:MAVEN_HOME "bin\mvn.cmd"
    }
    $cmd = Get-Command mvn -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $guess = "D:\develop\maven\apache-maven-3.9.11\bin\mvn.cmd"
    if (Test-Path $guess) { return $guess }
    throw "找不到 Maven（mvn）。请设置 MAVEN_HOME 或把 mvn 放进 PATH。"
}

$env:JAVA_HOME = Resolve-Jdk
$env:Path = (Join-Path $env:JAVA_HOME "bin") + ";" + $env:Path
$mvn = Resolve-Maven

Write-Host "[1/2] 构建后端（Maven 多模块）..." -ForegroundColor Cyan
$args = @("-s", "maven-local-settings.xml", "-B", "clean", "install")
if ($SkipTests) { $args += "-DskipTests" }
& $mvn @args
if ($LASTEXITCODE -ne 0) { throw "后端构建失败" }
Write-Host "      产物: loom-boot\target\loom.jar" -ForegroundColor Green

Write-Host "[2/2] 构建前端（Vue → dist）..." -ForegroundColor Cyan
Push-Location frontend
try {
    if (-not (Test-Path node_modules)) {
        Write-Host "      首次构建，安装依赖..." -ForegroundColor Yellow
        & npm.cmd install
        if ($LASTEXITCODE -ne 0) { throw "npm install 失败" }
    }
    & npm.cmd run build
    if ($LASTEXITCODE -ne 0) { throw "前端构建失败" }
} finally {
    Pop-Location
}
Write-Host "      产物: frontend\dist" -ForegroundColor Green

Write-Host ""
Write-Host "构建完成。用 pwsh -File scripts\run.ps1 启动后端，Nginx 指向 frontend\dist 即可。" -ForegroundColor Green
