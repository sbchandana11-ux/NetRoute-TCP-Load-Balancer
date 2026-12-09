@echo off
setlocal
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0stop-backends.ps1" %*
exit /b %ERRORLEVEL%
