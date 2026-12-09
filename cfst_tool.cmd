@echo off
chcp 65001 >nul 2>&1
title CF 优选测试台
cd /d "%~dp0"

where python >nul 2>&1
if errorlevel 1 (
    echo.
    echo   [错误] 没有找到 python，请先安装 Python 3.9+ 并加入 PATH。
    echo.
    pause
    exit /b 1
)

python -m cfspeed.main
if errorlevel 1 (
    echo.
    echo   程序异常退出，错误码 %errorlevel%
    pause
)
