# NetRoute — live failover and recovery demonstration.
# 1. Stops Backend-B (real process kill).
# 2. Waits until NetRoute marks it UNHEALTHY and verifies traffic avoids it.
# 3. Restarts Backend-B and waits for automatic recovery.
# 4. Verifies traffic returns to Backend-B.
$ErrorActionPreference = "Stop"

$root = Split-Path -Parent $PSScriptRoot
$proxyPort = 7000
$api = "http://localhost:8080"

function Get-Info([int]$Port) {
    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $client.Connect("127.0.0.1", $Port)
        $stream = $client.GetStream()
        # ASCII avoids a UTF-8 BOM, which the line protocol would treat as data.
        $writer = New-Object System.IO.StreamWriter($stream, [System.Text.Encoding]::ASCII)
        $writer.NewLine = "`n"
        $writer.AutoFlush = $true
        $reader = New-Object System.IO.StreamReader($stream, [System.Text.Encoding]::ASCII)
        $writer.WriteLine("INFO")
        $response = $reader.ReadLine()
        $writer.WriteLine("QUIT")
        $null = $reader.ReadLine()
        if ($response -match "name=([^\s]+)") { return $Matches[1] }
        return $response
    } finally {
        $client.Close()
    }
}

function Wait-BackendState([string]$Id, [string]$State, [int]$Seconds) {
    $deadline = (Get-Date).AddSeconds($Seconds)
    while ((Get-Date) -lt $deadline) {
        $health = Invoke-RestMethod -Uri "$api/api/health" -TimeoutSec 3
        $backend = $health.backends | Where-Object { $_.id -eq $Id }
        if ($backend.state -eq $State) { return $backend }
        Start-Sleep -Milliseconds 500
    }
    throw "Backend $Id did not reach $State within $Seconds seconds."
}

try {
    $null = Invoke-RestMethod -Uri "$api/api/overview" -TimeoutSec 3
} catch {
    Write-Host "NetRoute is not reachable. Start it first with scripts\start-netroute.bat"
    exit 1
}

$pidFile = Join-Path $root "backend-demo\run\Backend-B.pid"
if (-not (Test-Path $pidFile)) {
    throw "Backend-B PID file not found. Start the demo backends first."
}
$backendPid = (Get-Content $pidFile | Select-Object -First 1)
if (-not (Get-Process -Id $backendPid -ErrorAction SilentlyContinue)) {
    throw "Backend-B is not running (PID $backendPid)."
}

Write-Host "Stopping Backend-B (PID $backendPid) to simulate a crash..."
Stop-Process -Id $backendPid -Force
Remove-Item $pidFile -Force

$backend = Wait-BackendState -Id "backend-b" -State "UNHEALTHY" -Seconds 20
Write-Host "Detected: Backend-B is $($backend.state) after $($backend.consecutiveFailures) consecutive failed checks."

Write-Host ""
Write-Host "Opening 9 TCP connections while Backend-B is down:"
$duringOutage = @()
1..9 | ForEach-Object {
    $name = Get-Info -Port $proxyPort
    $duringOutage += $name
    Write-Host "  connection $_ -> $name"
}
if ($duringOutage -contains "Backend-B") {
    throw "FAIL: Backend-B received traffic while it was unhealthy."
}
Write-Host "PASS: no traffic was routed to the unhealthy backend."

Write-Host ""
Write-Host "Restarting Backend-B..."
& (Join-Path $PSScriptRoot "start-backends.ps1") | Out-Host

$backend = Wait-BackendState -Id "backend-b" -State "HEALTHY" -Seconds 25
Write-Host "Recovered: Backend-B is $($backend.state); the recovery threshold was reached automatically."

Write-Host ""
Write-Host "Opening 9 TCP connections after recovery:"
$afterRecovery = @()
1..9 | ForEach-Object {
    $name = Get-Info -Port $proxyPort
    $afterRecovery += $name
    Write-Host "  connection $_ -> $name"
}
if ($afterRecovery -notcontains "Backend-B") {
    throw "FAIL: recovered Backend-B did not return to the routing pool."
}
Write-Host "PASS: recovered backend is serving traffic again."
Write-Host ""
Write-Host "Failover and automatic recovery demonstrated successfully."
