@echo off
setlocal
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0stop-netroute.ps1" %*
exit /b %ERRORLEVEL%
