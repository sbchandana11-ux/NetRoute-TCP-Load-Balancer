# NetRoute — start the three demo TCP backends.
# Compiles backend-demo/*.java and starts Backend-A, Backend-B and Backend-C.
$ErrorActionPreference = "Stop"

$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$sourceDir = Join-Path $root "backend-demo"
$outDir = Join-Path $sourceDir "out"
$logDir = Join-Path $sourceDir "logs"
$runDir = Join-Path $sourceDir "run"
foreach ($dir in @($outDir, $logDir, $runDir)) {
    if (-not (Test-Path $dir)) { New-Item -ItemType Directory -Path $dir | Out-Null }
}

$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin\java.exe" } else { "java" }
$javac = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin\javac.exe" } else { "javac" }

Write-Host "Compiling demo backends..."
& $javac -d $outDir `
    (Join-Path $sourceDir "BackendServer.java") `
    (Join-Path $sourceDir "BackendA.java") `
    (Join-Path $sourceDir "BackendB.java") `
    (Join-Path $sourceDir "BackendC.java")
if ($LASTEXITCODE -ne 0) { throw "Backend compilation failed." }

function Start-DemoBackend {
    param([string]$Class, [string]$Name, [int]$Port)

    $pidFile = Join-Path $runDir "$Name.pid"
    if (Test-Path $pidFile) {
        $oldPid = (Get-Content $pidFile -ErrorAction SilentlyContinue | Select-Object -First 1)
        $oldProcess = if ($oldPid) {
            Get-CimInstance Win32_Process -Filter "ProcessId=$oldPid" -ErrorAction SilentlyContinue
        }
        # A PID can be reused by an unrelated process after a reboot. Only treat
        # the old PID as this backend if its command line really is the backend.
        if ($oldProcess -and $oldProcess.CommandLine -match 'backend-demo' -and $oldProcess.CommandLine -match [regex]::Escape($Class)) {
            Write-Host "$Name is already running (PID $oldPid, port $Port)."
            return
        }
        if ($oldPid) {
            Write-Host "$Name PID file was stale (PID $oldPid is not $Class); starting a new process."
        }
        Remove-Item $pidFile -Force -ErrorAction SilentlyContinue
    }

    $outLog = Join-Path $logDir "$Name.out.log"
    $errLog = Join-Path $logDir "$Name.err.log"
    $process = Start-Process -FilePath $java `
        -ArgumentList @("-cp", "`"$outDir`"", $Class, "--name", $Name, "--port", "$Port") `
        -WorkingDirectory $root `
        -RedirectStandardOutput $outLog `
        -RedirectStandardError $errLog `
        -WindowStyle Hidden `
        -PassThru
    $process.Id | Set-Content -Path $pidFile
    Start-Sleep -Milliseconds 350
    if ($process.HasExited) {
        throw "$Name exited immediately. See $errLog"
    }
    Write-Host "Started $Name on port $Port (PID $($process.Id))."
}

Start-DemoBackend -Class "BackendA" -Name "Backend-A" -Port 9001
Start-DemoBackend -Class "BackendB" -Name "Backend-B" -Port 9002
Start-DemoBackend -Class "BackendC" -Name "Backend-C" -Port 9003

Write-Host ""
Write-Host "Demo backends are listening on 9001, 9002 and 9003."
Write-Host "Stop them with scripts\stop-backends.bat"
