@echo off
rem Double-click launcher: starts PageLens (dashboard, REST API, scheduled syncs) and opens it in the browser.
rem If PageLens is already running, it only opens the browser. Close this window (or Ctrl+C) to stop PageLens.
rem The server itself is started by scripts\pagelens-web.cmd (Java lookup, folders, jar check).
setlocal
set "ROOT=%~dp0"

rem Port: PAGELENS_WEB_PORT from the environment, else from .env, else 8015 (the app's default).
set "PORT=%PAGELENS_WEB_PORT%"
if not defined PORT if exist "%ROOT%.env" (
  for /f "usebackq eol=# tokens=1,* delims==" %%a in ("%ROOT%.env") do if /i "%%a"=="PAGELENS_WEB_PORT" set "PORT=%%b"
)
if not defined PORT set "PORT=8015"
set "URL=http://127.0.0.1:%PORT%"
title PageLens - %URL%

rem Already running? Then just open it.
curl -s -m 2 "%URL%/actuator/health" 2>nul | findstr /c:"UP" >nul
if not errorlevel 1 (
  echo PageLens is already running on %URL%. Opening the browser.
  start "" "%URL%"
  exit /b 0
)

rem Open the browser once the server answers (checks every second, gives up after 2 minutes). It runs in its own
rem minimized window: never "start /b" here, a hidden PowerShell sharing this console would hide this window too.
start "" /min powershell -NoProfile -WindowStyle Hidden -Command "$u='%URL%'; for ($i = 0; $i -lt 120; $i++) { try { if ((Invoke-WebRequest -UseBasicParsing -TimeoutSec 2 ($u + '/actuator/health')).StatusCode -eq 200) { Start-Process $u; break } } catch {}; Start-Sleep -Seconds 1 }"

echo Starting PageLens on %URL% ... the browser opens when it is ready. Close this window to stop it.
call "%ROOT%scripts\pagelens-web.cmd" %*
