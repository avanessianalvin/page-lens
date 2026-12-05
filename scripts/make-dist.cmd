@echo off
rem Double-click: packs PageLens for another machine into dist\PageLens-<date>.zip (no .env, no data).
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0make-dist.ps1"
pause
