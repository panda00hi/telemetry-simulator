@echo off
chcp 65001 >nul 2>&1
setlocal enableextensions

cd /d "%~dp0"

set "APP_NAME=FieldLab Telemetry Simulator"
set "DEFAULT_PORT=19090"
set "PORT=%DEFAULT_PORT%"
set "PID_FILE=%~dp0simulator.pid"
set "OUT_LOG=%~dp0simulator.log"
set "ERR_LOG=%~dp0simulator.err.log"
set "TMP_OUT=%TEMP%\fieldlab_sim_%RANDOM%.tmp"

if not "%~2"=="" set "PORT=%~2"

call :RESOLVE_JAR

if "%~1"=="" goto :MENU

set "CMD=%~1"
if /i "%CMD%"=="start" (
    call :DO_START
    exit /b
)
if /i "%CMD%"=="stop" (
    call :DO_STOP
    exit /b
)
if /i "%CMD%"=="restart" (
    call :DO_RESTART
    exit /b
)
if /i "%CMD%"=="status" (
    call :DO_STATUS
    exit /b
)

echo 用法: %~nx0 [start^|stop^|restart^|status] [port]
echo 示例:
echo   %~nx0 start
echo   %~nx0 start 19100
echo   %~nx0 stop
echo   %~nx0 restart
echo   %~nx0 status
exit /b 1

:MENU
cls
echo ==================================================
echo   %APP_NAME%  (端口: %PORT%)
if defined JAR_NAME (
    echo   JAR: %JAR_NAME%
) else (
    echo   JAR: [未找到，请将 jar 包放在本脚本同目录]
)
echo ==================================================
call :DO_STATUS
echo.
echo   [1] 启动服务 (Start)
echo   [2] 停止服务 (Stop)
echo   [3] 重启服务 (Restart)
echo   [4] 查看状态 (Status)
echo   [5] 打开工作台页面 (http://127.0.0.1:%PORT%)
echo   [0] 退出 (Exit)
echo ==================================================
set "CHOICE="
set /p "CHOICE=请输入选项 [0-5]: "

if "%CHOICE%"=="1" (
    call :DO_START
    pause
    goto :MENU
)
if "%CHOICE%"=="2" (
    call :DO_STOP
    pause
    goto :MENU
)
if "%CHOICE%"=="3" (
    call :DO_RESTART
    pause
    goto :MENU
)
if "%CHOICE%"=="4" (
    call :DO_STATUS
    pause
    goto :MENU
)
if "%CHOICE%"=="5" (
    start "" "http://127.0.0.1:%PORT%"
    goto :MENU
)
if "%CHOICE%"=="0" exit /b 0
goto :MENU

:RESOLVE_JAR
set "JAR_PATH="
set "JAR_NAME="
for %%F in ("%~dp0telemetry-simulator*.jar") do (
    if not defined JAR_PATH (
        set "JAR_PATH=%%~fF"
        set "JAR_NAME=%%~nxF"
    )
)
if defined JAR_PATH exit /b 0
for %%F in ("%~dp0*.jar") do (
    if not defined JAR_PATH (
        set "JAR_PATH=%%~fF"
        set "JAR_NAME=%%~nxF"
    )
)
exit /b 0

:FIND_RUNNING_PID
set "RUNNING_PID="
set "FILE_PID="
if not exist "%PID_FILE%" goto :FIND_BY_CMDLINE
set /p FILE_PID=<"%PID_FILE%"
if defined FILE_PID set "FILE_PID=%FILE_PID: =%"
if not defined FILE_PID goto :FIND_BY_CMDLINE

powershell -NoProfile -ExecutionPolicy Bypass -Command "$n=0; if([int]::TryParse('%FILE_PID%',[ref]$n)){ $p=Get-CimInstance Win32_Process -Filter ('ProcessId='+$n) -ErrorAction SilentlyContinue; if($p -and $p.Name -like 'java*'){ $p.ProcessId } }" > "%TMP_OUT%" 2>nul
set /p RUNNING_PID=<"%TMP_OUT%"
del /f /q "%TMP_OUT%" >nul 2>&1
if defined RUNNING_PID set "RUNNING_PID=%RUNNING_PID: =%"
if defined RUNNING_PID exit /b 0

:FIND_BY_CMDLINE
if not defined JAR_NAME exit /b 0
powershell -NoProfile -ExecutionPolicy Bypass -Command "$p=Get-CimInstance Win32_Process -ErrorAction SilentlyContinue | Where-Object { $_.Name -like 'java*' -and $_.CommandLine -like '*%JAR_NAME%*' } | Select-Object -First 1; if($p){ $p.ProcessId }" > "%TMP_OUT%" 2>nul
set /p RUNNING_PID=<"%TMP_OUT%"
del /f /q "%TMP_OUT%" >nul 2>&1
if defined RUNNING_PID set "RUNNING_PID=%RUNNING_PID: =%"
exit /b 0

:DO_START
where java >nul 2>&1
if errorlevel 1 (
    echo [错误] 未检测到 Java，请确认已安装 Java 21 并配置 PATH。
    exit /b 1
)

call :RESOLVE_JAR
if not defined JAR_PATH (
    echo [错误] 未在本脚本同目录找到 JAR 文件，请将 jar 包与 %~nx0 放在同一目录下。
    exit /b 1
)

call :FIND_RUNNING_PID
if defined RUNNING_PID (
    echo [提示] 服务已在运行中，PID: %RUNNING_PID%，地址: http://127.0.0.1:%PORT%
    exit /b 0
)

echo [信息] 正在后台启动 %JAR_NAME% (端口 %PORT%)...
set "NEW_PID="
powershell -NoProfile -ExecutionPolicy Bypass -Command "$p=Start-Process -FilePath 'java' -ArgumentList @('-jar','%JAR_PATH%','--server.port=%PORT%') -WorkingDirectory '%~dp0.' -WindowStyle Hidden -RedirectStandardOutput '%OUT_LOG%' -RedirectStandardError '%ERR_LOG%' -PassThru; $p.Id" > "%TMP_OUT%" 2>nul
set /p NEW_PID=<"%TMP_OUT%"
del /f /q "%TMP_OUT%" >nul 2>&1
if defined NEW_PID set "NEW_PID=%NEW_PID: =%"

if not defined NEW_PID (
    echo [错误] 启动进程失败，请检查 Java 环境或日志文件。
    exit /b 1
)

>"%PID_FILE%" echo %NEW_PID%

set "READY="
powershell -NoProfile -ExecutionPolicy Bypass -Command "$ok=$false; for($i=0;$i -lt 30;$i++){ Start-Sleep -Milliseconds 500; if(-not (Get-Process -Id %NEW_PID% -ErrorAction SilentlyContinue)){ break }; try{ $r=Invoke-WebRequest -UseBasicParsing -Uri 'http://127.0.0.1:%PORT%/api/v1/simulations/status' -TimeoutSec 2; if($r.StatusCode -eq 200){ $ok=$true; break } }catch{} }; if($ok){ 'OK' }else{ 'FAIL' }" > "%TMP_OUT%" 2>nul
set /p READY=<"%TMP_OUT%"
del /f /q "%TMP_OUT%" >nul 2>&1
if defined READY set "READY=%READY: =%"

if "%READY%"=="OK" (
    echo [成功] 服务已启动，PID: %NEW_PID%
    echo [地址] http://127.0.0.1:%PORT%
    echo [日志] %OUT_LOG%
    exit /b 0
)

echo [警告] 服务未在预期时间内就绪，请检查日志:
echo        %OUT_LOG%
echo        %ERR_LOG%
exit /b 1

:DO_STOP
call :FIND_RUNNING_PID
if not defined RUNNING_PID (
    if exist "%PID_FILE%" del /f /q "%PID_FILE%" >nul 2>&1
    echo [提示] 服务当前未运行。
    exit /b 0
)

echo [信息] 正在停止服务 (PID: %RUNNING_PID%)...
taskkill /F /T /PID %RUNNING_PID% >nul 2>&1
if errorlevel 1 (
    echo [错误] 停止进程 %RUNNING_PID% 失败，请尝试以管理员权限运行或手动结束进程。
    exit /b 1
)

if exist "%PID_FILE%" del /f /q "%PID_FILE%" >nul 2>&1
echo [成功] 服务已停止。
exit /b 0

:DO_RESTART
call :DO_STOP
timeout /t 1 /nobreak >nul
call :DO_START
exit /b

:DO_STATUS
call :FIND_RUNNING_PID
if defined RUNNING_PID (
    echo [状态] 运行中，PID: %RUNNING_PID%，地址: http://127.0.0.1:%PORT%
    exit /b 0
) else (
    echo [状态] 已停止
    exit /b 1
)
