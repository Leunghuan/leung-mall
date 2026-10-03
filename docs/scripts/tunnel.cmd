@echo off
setlocal
chcp 65001 >nul
REM ==========================================================================
REM  SSH 隧道启动脚本 —— 每次开机第一条命令
REM
REM  作用：把 Ubuntu 虚拟机里的 MySQL(3306) / Redis(6379)
REM        映射到宿主机的 3307 / 6380
REM
REM  为什么是 3307 / 6380：这两个端口写在 application.yaml 里，不是笔误。
REM  改这里的端口号，就要同步改 application.yaml。
REM ==========================================================================

REM >>>>>>>>>>>>>>>>>> 只需要改这一行 <<<<<<<<<<<<<<<<<<<<
set VM=user@192.168.1.100
REM >>>>>>>>>>>>>>>>>>>>>>>>>><<<<<<<<<<<<<<<<<<<<<<<<<<<<<

echo.
echo  隧道映射：
echo    本机 127.0.0.1:3307  ---^>  虚拟机 127.0.0.1:3306   (MySQL)
echo    本机 127.0.0.1:6380  ---^>  虚拟机 127.0.0.1:6379   (Redis)
echo.
echo  目标：%VM%
echo  保持此窗口开启；关闭窗口 = 断开隧道（应用会连不上数据库）
echo  按 Ctrl+C 停止
echo.

REM ServerAliveInterval/CountMax：每 30 秒心跳，90 秒无响应就主动退出。
REM   不加这两个参数，网络切换后隧道会"假死"——端口还在监听但数据发不出去，
REM   表现为应用连数据库超时，是最难排查的一种故障。
REM ExitOnForwardFailure=yes：若本机 3307/6380 已被占用，立即报错退出，
REM   而不是静默地"转发失败但 SSH 还连着"。
ssh -N ^
    -o ServerAliveInterval=30 ^
    -o ServerAliveCountMax=3 ^
    -o ExitOnForwardFailure=yes ^
    -L 3307:127.0.0.1:3306 ^
    -L 6380:127.0.0.1:6379 ^
    -L 9092:127.0.0.1:9092 ^
    %VM%

echo.
echo  [!] 隧道已退出（exit code %ERRORLEVEL%）
echo      如果是因为端口被占用，先检查是否已经有一个隧道在跑。
pause
