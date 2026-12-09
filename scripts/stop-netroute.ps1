# NetRoute — stop the load balancer gracefully and verify the ports are released.
$ErrorActionPreference = "SilentlyContinue"

$root = Split-Path -Parent $PSScriptRoot
$pidFile = Join-Path $root "netroute.pid"

$processId = $null
if (Test-Path $pidFile) {
    $processId = (Get-Content $pidFile | Select-Object -First 1)
}

$live = $false
if ($processId) {
    $proc = Get-CimInstance Win32_Process -Filter "ProcessId=$processId" -ErrorAction SilentlyContinue
    $live = $proc -and $proc.CommandLine -match 'netroute'
}
if (-not $live) {
    # No usable PID file: find the process that actually owns the NetRoute ports.
    $listener = Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue |
        Where-Object { $_.LocalPort -in 7000, 8080 } |
        Select-Object -First 1
    if ($listener) {
        $candidate = Get-CimInstance Win32_Process -Filter "ProcessId=$($listener.OwningProcess)" -ErrorAction SilentlyContinue
        if ($candidate -and $candidate.CommandLine -match 'netroute') {
            $processId = $listener.OwningProcess
            $live = $true
        }
    }
}

if ($live) {
    Write-Host "Stopping NetRoute (PID $processId) gracefully..."
    $requested = $false
    try {
        # The local admin endpoint closes the Spring context on a separate thread,
        # so the proxy drains connections and releases the listener before exit.
        Invoke-RestMethod -Method Post -Uri "http://localhost:8080/api/admin/shutdown" -TimeoutSec 5 | Out-Null
        $requested = $true
        Write-Host "Graceful shutdown requested."
    } catch {
        Write-Host "Admin endpoint unavailable; forcing termination."
        & taskkill /PID $processId /T /F | Out-Null
    }
    $deadline = (Get-Date).AddSeconds(30)
    while ((Get-Date) -lt $deadline -and (Get-Process -Id $processId -ErrorAction SilentlyContinue)) {
        Start-Sleep -Milliseconds 300
    }
    if (Get-Process -Id $processId -ErrorAction SilentlyContinue) {
        Write-Host "Graceful stop timed out; forcing process termination."
        & taskkill /PID $processId /T /F | Out-Null
    }
    if ($requested) {
        Write-Host "NetRoute stopped gracefully."
    } else {
        Write-Host "NetRoute stopped."
    }
} else {
    Write-Host "NetRoute was not running (no live PID file)."
}

Remove-Item $pidFile -Force -ErrorAction SilentlyContinue

$busy = Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue |
    Where-Object { $_.LocalPort -in 7000, 8080 }
if ($busy) {
    Write-Host "Warning: these ports are still listening:"
    $busy | Select-Object LocalPort, OwningProcess | Format-Table -AutoSize
    exit 1
}
Write-Host "Ports 7000 (TCP proxy) and 8080 (dashboard) are free."
