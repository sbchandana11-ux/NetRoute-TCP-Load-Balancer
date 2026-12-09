@echo off
setlocal
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0demo-failover.ps1" %*
exit /b %ERRORLEVEL%
