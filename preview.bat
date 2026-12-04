@echo off
setlocal EnableExtensions
chcp 65001 >nul
rem One-click local preview: VitePress dev server with hot reload (xbb-notes)
cd /d "%~dp0"

where npm >nul 2>&1
if errorlevel 1 (
  echo [ERROR] npm not found in PATH.
  goto :end
)

if not exist "node_modules" (
  echo node_modules not found, running npm install ...
  call npm install
  if errorlevel 1 (
    echo [ERROR] npm install failed.
    goto :end
  )
)

echo === Local preview: http://localhost:5173/xbb-notes/ ===
echo If port 5173 is busy, use the URL printed below. Press Ctrl+C to stop.
echo.
call npm run docs:dev -- --open

:end
echo.
pause
endlocal
