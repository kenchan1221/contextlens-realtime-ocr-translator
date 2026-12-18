@echo off
cd /d "%~dp0"
if not exist ".venv\Scripts\pythonw.exe" (
    echo 找不到 .venv，請先執行 README.md 中的安裝步驟。
    pause
    exit /b 1
)
start "" ".venv\Scripts\pythonw.exe" app.py
