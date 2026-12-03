$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$jdk = "D:\dev\language\jdk-21"
if (-not (Test-Path $jdk)) { throw "JDK 21 not found: $jdk" }
$env:JAVA_HOME = $jdk
$env:Path = "$jdk\bin;D:\dev\git\cmd;" + $env:Path
$env:LOOM_GIT_EXE = "D:\dev\git\cmd\git.exe"

Push-Location frontend
npm run build
Pop-Location
mvn -q -DskipTests package
Write-Host "Built target\loom-0.1.0.jar"
