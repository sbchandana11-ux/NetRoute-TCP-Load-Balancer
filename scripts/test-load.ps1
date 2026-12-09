# NetRoute — run the Java load-testing client.
# Any arguments are passed straight through, for example:
#   scripts\test-load.bat --clients 30 --connections 300 --messages 5
param(
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$ClientArgs
)
$ErrorActionPreference = "Stop"

$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$classes = Join-Path $root "target\classes"
if (-not (Test-Path (Join-Path $classes "com\netroute\loadtest\LoadTestClient.class"))) {
    Write-Host "Load-test classes not found; compiling the project..."
    if (Test-Path (Join-Path $root "mvnw.cmd")) {
        & (Join-Path $root "mvnw.cmd") -B -DskipTests package
    } else {
        & mvn -B -DskipTests package
    }
    if ($LASTEXITCODE -ne 0) { throw "Build failed." }
}

$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin\java.exe" } else { "java" }

if (-not $ClientArgs -or $ClientArgs.Count -eq 0) {
    $ClientArgs = @("--clients", "20", "--connections", "200", "--messages", "3")
}

& $java -cp $classes com.netroute.loadtest.LoadTestClient @ClientArgs
exit $LASTEXITCODE
