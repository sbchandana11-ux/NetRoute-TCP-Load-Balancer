@echo off
setlocal
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0start-backends.ps1" %*
exit /b %ERRORLEVEL%
