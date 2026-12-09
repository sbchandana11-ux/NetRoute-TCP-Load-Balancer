@echo off
setlocal
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0start-netroute.ps1" %*
exit /b %ERRORLEVEL%
