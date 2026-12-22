@echo off
rem Builds the Windows installer and publishes it to the local update feed.
rem Version is bumped by hand in desktop\package.json before running this.
rem Requirements: Node 22, npm install already done in desktop\.
rem Feed directory: %UPDATES_DIR%\windows (default D:\wyre\updates\windows).
setlocal
set "ROOT=%~dp0.."
if "%UPDATES_DIR%"=="" set "UPDATES_DIR=%ROOT%\updates"

pushd "%ROOT%\desktop"
call npm run dist
if errorlevel 1 (
  popd
  echo Ошибка сборки установщика.
  exit /b 1
)
popd

node "%ROOT%\scripts\release-desktop.mjs"
if errorlevel 1 exit /b 1
endlocal
