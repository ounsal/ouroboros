@echo off
cd /d "%~dp0"
"C:\Users\oltac\AppData\Local\Programs\Python\Python313\python.exe" sync_all.py
exit /b %ERRORLEVEL%
