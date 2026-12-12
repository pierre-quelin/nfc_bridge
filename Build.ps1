param([string]$Task = "assembleDebug")
$ErrorActionPreference = "Stop"
.\gradlew.bat $Task
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
