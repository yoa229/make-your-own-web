$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$jdk = "D:\dev\language\jdk-21"
$git = "D:\dev\git\cmd\git.exe"
if (-not (Test-Path $jdk)) { throw "JDK 21 not found: $jdk" }
if (-not (Test-Path $git)) { throw "Git not found: $git" }

$env:JAVA_HOME = $jdk
$env:Path = "$jdk\bin;" + (Split-Path $git) + ";" + $env:Path
$env:LOOM_GIT_EXE = $git

$jar = Join-Path $root "target\loom-0.1.0.jar"
if (-not (Test-Path $jar)) {
  mvn -q -DskipTests package
}
java -jar $jar
