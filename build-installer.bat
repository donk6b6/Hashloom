@echo off
setlocal

REM Hashloom Stage 5-3 - Single Windows Installer (setup.exe) Build Wrapper
REM Delegates to build-installer.ps1 without mutating global/session environment variables.

set "SCRIPT_DIR=%~dp0"
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%SCRIPT_DIR%build-installer.ps1" %*
set "EXIT_CODE=%ERRORLEVEL%"

exit /b %EXIT_CODE%
