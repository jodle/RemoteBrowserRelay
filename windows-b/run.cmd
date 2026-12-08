@echo off
setlocal
cd /d "%~dp0"
where py >nul 2>nul
if not errorlevel 1 (
    py -3 -c "import sys; sys.exit(sys.version_info < (3, 10))" >nul 2>nul
    if not errorlevel 1 (
        set "RELAY_PYTHON=py -3"
        goto python_found
    )
)
where python >nul 2>nul
if not errorlevel 1 (
    python -c "import sys; sys.exit(sys.version_info < (3, 10))" >nul 2>nul
    if not errorlevel 1 (
        set "RELAY_PYTHON=python"
        goto python_found
    )
)
echo Python 3.10 or newer was not found.
echo Install Python with Tcl/Tk and enable "Add python.exe to PATH".
echo Then open a NEW Command Prompt and run this script again.
pause
exit /b 1
:python_found
%RELAY_PYTHON% app.py
if errorlevel 1 pause
