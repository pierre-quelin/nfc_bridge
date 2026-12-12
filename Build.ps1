param([string]$Task = "assembleDebug")
$ErrorActionPreference = "Stop"
$cmd = if (Test-Path ".\gradlew.bat") { ".\gradlew.bat" } else { "gradle" }
& $cmd $Task
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
