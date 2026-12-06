@echo off
rem 速吉学习一键本地部署：Windows 双击入口。
rem 实际逻辑全部在 deploy-local.ps1，本文件只负责切换目录并转发参数。
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0deploy-local.ps1" %*
echo.
pause
