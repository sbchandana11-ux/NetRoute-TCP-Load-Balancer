# NetRoute — print a compact live status report from the REST API.
$ErrorActionPreference = "Stop"

try {
    $overview = Invoke-RestMethod -Uri "http://localhost:8080/api/overview" -TimeoutSec 3
    $backends = Invoke-RestMethod -Uri "http://localhost:8080/api/backends" -TimeoutSec 3
} catch {
    Write-Host "NetRoute is not reachable on http://localhost:8080. Start it with scripts\start-netroute.bat"
    exit 1
}

Write-Host "NetRoute status"
Write-Host "  System      : $($overview.systemStatus)"
Write-Host "  Dashboard   : http://localhost:$($overview.dashboardPort)"
Write-Host "  TCP proxy   : port $($overview.listeningPort)"
Write-Host "  Algorithm   : $($overview.algorithmDisplayName)"
Write-Host "  Uptime      : $($overview.uptimeSeconds)s"
Write-Host "  Connections : $($overview.activeConnections) active, $($overview.totalConnections) total, $($overview.failedConnections) failed"
Write-Host "  Failures    : $($overview.backendFailureCount) backend failures, $($overview.failoverCount) connection failovers"
Write-Host "  Messages    : $($overview.clientMessages) client -> $($overview.backendMessages) backend"
Write-Host "  Bytes       : $($overview.bytesToBackend) to backends, $($overview.bytesToClient) to clients"
Write-Host ""

$backends | ForEach-Object {
    $latency = if ($_.lastHealthCheckEpochMs -gt 0) { "$($_.lastHealthCheckLatencyMs) ms" } else { "n/a" }
    [PSCustomObject]@{
        Backend      = $_.name
        State        = $_.state
        Active       = $_.activeConnections
        Total        = $_.totalConnections
        Checks       = "$($_.healthCheckSuccesses)/$($_.healthCheckFailures)"
        LastLatency  = $latency
    }
} | Format-Table -AutoSize
