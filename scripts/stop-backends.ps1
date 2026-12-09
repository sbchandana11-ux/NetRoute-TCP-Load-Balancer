# NetRoute — stop the three demo TCP backends using their PID files.
$ErrorActionPreference = "SilentlyContinue"

$root = Split-Path -Parent $PSScriptRoot
$runDir = Join-Path $root "backend-demo\run"

if (-not (Test-Path $runDir)) {
    Write-Host "No backend run directory found; nothing to stop."
    exit 0
}

$stopped = 0
Get-ChildItem -Path $runDir -Filter "*.pid" | ForEach-Object {
    $name = [System.IO.Path]::GetFileNameWithoutExtension($_.Name)
    $processId = (Get-Content $_.FullName | Select-Object -First 1)
    $process = if ($processId) {
        Get-CimInstance Win32_Process -Filter "ProcessId=$processId" -ErrorAction SilentlyContinue
    }
    if ($process -and $process.CommandLine -match 'backend-demo') {
        # /T also stops the real JVM when the PID is the javapath launcher shim,
        # and the command-line check avoids killing an unrelated reused PID.
        & taskkill /PID $processId /T /F 2>&1 | Out-Null
        Write-Host "Stopped $name (PID $processId)."
        $stopped++
    } else {
        Write-Host "$name was not running; removing stale PID file."
    }
    Remove-Item $_.FullName -Force
}

Write-Host "Stopped $stopped demo backend(s)."
