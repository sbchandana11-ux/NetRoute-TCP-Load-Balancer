# NetRoute — start the load balancer and wait for the dashboard to answer.
param(
    [switch]$NoBrowser
)
$ErrorActionPreference = "Stop"

$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$logDir = Join-Path $root "logs"
if (-not (Test-Path $logDir)) { New-Item -ItemType Directory -Path $logDir | Out-Null }
$pidFile = Join-Path $root "netroute.pid"
$jar = Join-Path $root "target\netroute.jar"
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin\java.exe" } else { "java" }

if (Test-Path $pidFile) {
    $oldPid = (Get-Content $pidFile -ErrorAction SilentlyContinue | Select-Object -First 1)
    $oldProcess = if ($oldPid) {
        Get-CimInstance Win32_Process -Filter "ProcessId=$oldPid" -ErrorAction SilentlyContinue
    }
    # A PID can be reused after a reboot; verify the command line before trusting it.
    if ($oldProcess -and $oldProcess.CommandLine -match 'netroute') {
        Write-Host "NetRoute is already running (PID $oldPid)."
        if (-not $NoBrowser) { Start-Process "http://localhost:8080" }
        exit 0
    }
    if ($oldPid) {
        Write-Host "Ignoring stale NetRoute PID file (PID $oldPid is not NetRoute)."
    }
    Remove-Item $pidFile -Force -ErrorAction SilentlyContinue
}

if (-not (Test-Path $jar)) {
    Write-Host "target\netroute.jar not found; building it now..."
    if (Test-Path (Join-Path $root "mvnw.cmd")) {
        & (Join-Path $root "mvnw.cmd") -B -DskipTests package
    } else {
        & mvn -B -DskipTests package
    }
    if ($LASTEXITCODE -ne 0) { throw "Maven build failed." }
}

$outLog = Join-Path $logDir "netroute.out.log"
$errLog = Join-Path $logDir "netroute.err.log"
$process = Start-Process -FilePath $java `
    -ArgumentList @("-jar", "`"$jar`"") `
    -WorkingDirectory $root `
    -RedirectStandardOutput $outLog `
    -RedirectStandardError $errLog `
    -WindowStyle Hidden `
    -PassThru
$process.Id | Set-Content -Path $pidFile

Write-Host "Starting NetRoute (PID $($process.Id))..."
$deadline = (Get-Date).AddSeconds(60)
$ready = $false
while ((Get-Date) -lt $deadline) {
    if ($process.HasExited) {
        Remove-Item $pidFile -Force -ErrorAction SilentlyContinue
        throw "NetRoute exited during startup. See $errLog"
    }
    try {
        $overview = Invoke-RestMethod -Uri "http://localhost:8080/api/overview" -TimeoutSec 2
        if ($overview.proxyRunning) { $ready = $true; break }
    } catch {
        Start-Sleep -Milliseconds 500
    }
}

if (-not $ready) {
    throw "NetRoute did not become ready within 60 seconds. See $outLog"
}

Write-Host ""
Write-Host "NetRoute is running."
Write-Host "  Dashboard : http://localhost:8080"
Write-Host "  TCP proxy : localhost:$($overview.listeningPort)"
Write-Host "  Algorithm : $($overview.algorithmDisplayName)"
Write-Host "  Backends  : $($overview.healthyBackends)/$($overview.backendCount) healthy"
Write-Host "Stop with scripts\stop-netroute.bat"

if (-not $NoBrowser) { Start-Process "http://localhost:8080" }
