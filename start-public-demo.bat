@echo off
chcp 65001 >nul
cd /d %~dp0
echo ============================================
echo  AI 智能阅卷系统 - 公网演示（免费）
echo  保持本窗口打开，关闭后公网链接失效
echo ============================================
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0start-public-demo.ps1"
echo.
pause
