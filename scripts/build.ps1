# NetRoute — build the executable jar (tests included).
$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

if (Test-Path (Join-Path $root "mvnw.cmd")) {
    & (Join-Path $root "mvnw.cmd") -B clean package
} else {
    & mvn -B clean package
}
exit $LASTEXITCODE
