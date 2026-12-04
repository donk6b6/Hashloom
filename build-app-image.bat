@echo off
setlocal

REM Hashloom Stage 5-2 - Windows Standalone App-Image Build Wrapper
REM Delegates to build-app-image.ps1 without mutating global/session environment variables.

set "SCRIPT_DIR=%~dp0"
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%SCRIPT_DIR%build-app-image.ps1" %*
set "EXIT_CODE=%ERRORLEVEL%"

exit /b %EXIT_CODE%
