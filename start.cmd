@echo off
cd /d "%~dp0"
if not exist target\telemetry-simulator-1.0.0.jar (
  call mvn -q -DskipTests package
  if errorlevel 1 exit /b 1
)
java -jar target\telemetry-simulator-1.0.0.jar %*
