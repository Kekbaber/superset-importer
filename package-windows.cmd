@echo off
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0package-windows.ps1" %*
if errorlevel 1 (
    echo.
    echo Build failed.
    exit /b 1
)
