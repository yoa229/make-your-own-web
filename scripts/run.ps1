# ===========================================================================
#  织站 / Loom v2 —— 启动后端
#
#  用法：  pwsh -File scripts\run.ps1
#          pwsh -File scripts\run.ps1 -DataDir D:\somewhere\loom-data
#          pwsh -File scripts\run.ps1 -Build      # 先构建再启动
#
#  注意：前端由 Nginx 托管，本脚本只起后端（:8080）。
#        完整访问入口是 Nginx 的 :8090，配置见 deploy\nginx\nginx.conf。
# ===========================================================================
param(
    [string]$DataDir = "",
    [switch]$Build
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

function Resolve-Git {
    if ($env:LOOM_GIT_EXE -and (Test-Path $env:LOOM_GIT_EXE)) { return $env:LOOM_GIT_EXE }
    $cmd = Get-Command git -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $guess = "D:\develop\git\Git\cmd\git.exe"
    if (Test-Path $guess) { return $guess }
    Write-Warning "找不到 git，站点版本历史将不可用"
    return ""
}

$env:JAVA_HOME = Resolve-Jdk

$jar = Join-Path $root "loom-boot\target\loom.jar"
if ($Build -or -not (Test-Path $jar)) {
    Write-Host "loom.jar 不存在或指定了 -Build，先构建..." -ForegroundColor Yellow
    & (Join-Path $PSScriptRoot "build.ps1") -SkipTests
    if ($LASTEXITCODE -ne 0 -or -not (Test-Path $jar)) { throw "构建失败，未产出 loom-boot\target\loom.jar" }
}

# 数据目录：默认工作区下的 loom-data（与 deploy\nginx\nginx.conf 的 /s/ 根一致）
if ([string]::IsNullOrWhiteSpace($DataDir)) {
    $DataDir = Join-Path $root "loom-data"
}
$env:LOOM_DATA_DIR = $DataDir

$git = Resolve-Git
if ($git) { $env:LOOM_GIT_EXE = $git }

Write-Host ""
Write-Host "  数据目录 : $DataDir" -ForegroundColor Cyan
Write-Host "  后端     : http://127.0.0.1:8080" -ForegroundColor Cyan
Write-Host "  入口     : http://127.0.0.1:8090  (需先启动 Nginx)" -ForegroundColor Cyan
Write-Host ""
Write-Host "  Nginx 启动命令：" -ForegroundColor DarkGray
Write-Host "    D:\develop\nginx\nginx.exe ``" -ForegroundColor DarkGray
Write-Host "      -p $root\.nginx ``" -ForegroundColor DarkGray
Write-Host "      -c $root\deploy\nginx\nginx.conf" -ForegroundColor DarkGray
Write-Host ""

& (Join-Path $env:JAVA_HOME "bin\java.exe") -jar $jar
