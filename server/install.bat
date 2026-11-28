@echo off
chcp 65001 >nul
set PY=
where py >nul 2>nul && set PY=py -3
if not defined PY where python >nul 2>nul && set PY=python
if not defined PY (
  echo Python is not installed. Install it first:  winget install Python.Python.3.12
  pause
  exit /b 1
)
%PY% "%~dp0seojae_server.py" --install %*
echo.
pause
